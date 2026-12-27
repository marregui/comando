package dev.marregui.comando.db;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.schema.Schema;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/// [DbAdapter] against QuestDB in a container; skipped without Docker. QuestDB takes a BEGIN and has no savepoints; a
/// statement that fails drops what the transaction wrote before it, and neither the failure nor the commit says so.
///
/// - No question of comando's or of an agent's costs the user the rows of an open transaction: an agent is refused, a
///   schema load waits for the transaction's end.
/// - A commit after a failed statement is told as failed, with what the server keeps.
/// - A transaction an agent began takes the agent's statements.
@Testcontainers(disabledWithoutDocker = true)
class DbAdapterQuestDbTest {

    @Container
    static final GenericContainer<?> QUESTDB = new GenericContainer<>("questdb/questdb:10.4.0")
            .withExposedPorts(8812).waitingFor(Wait.forListeningPort());

    /** The bound on each wait, which a passing test ends early; a choice, generous for a loaded CI runner. */
    private static final Duration WAIT = Duration.ofSeconds(30);

    private static ConnectionSpec spec;
    private final RecordingSink sink = new RecordingSink();
    private final SchemaRegistry schemas = new SchemaRegistry();
    private DbAdapter db;

    @BeforeAll
    static void spec() {
        spec = new ConnectionSpec("quest", QUESTDB.getHost(), QUESTDB.getMappedPort(8812), "qdb", "admin", "quest",
                false, "disable");
    }

    @BeforeEach
    void setUp() {
        db = new DbAdapter(sink, new ResultRegistry(), schemas, new DbSettings(0, 1_000, 500, 60, 1_000L));
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    /// An agent's query or a description, one that would answer and one that would fail, is refused with the reason
    /// while the user has a transaction open, and answered after it; the commit keeps the user's row.
    @ParameterizedTest
    @ValueSource(strings = {"query", "failing query", "description", "failing description"})
    void anAgentIsRefusedInsideTheUsersTransactionAndCostsItNothing(final String question) throws Exception {
        final String table = "asked_" + question.replace(' ', '_');
        create(table);
        db.execute(1L, spec, "BEGIN");
        db.execute(2L, spec, "INSERT INTO " + table + " VALUES (1)");
        final CompletableFuture<QueryPort.Rows> refused = ask(question, table);
        db.execute(3L, spec, "COMMIT");

        assertThatThrownBy(() -> refused.get(WAIT.toSeconds(), TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class).hasMessageContaining("transaction open");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 3L, WAIT);
        assertThat(idsBehindAMarker(table)).containsExactlyInAnyOrder("1", "99");
        if (!question.startsWith("failing")) {
            assertThat(ask(question, table).get(WAIT.toSeconds(), TimeUnit.SECONDS).rows()).isNotEmpty();
        }
    }

    /// A schema load asked while the user has a transaction open is answered once it ended, without a notice, and the
    /// commit keeps the user's row.
    @Test
    void aSchemaLoadWaitsForTheEndOfTheUsersTransaction() throws Exception {
        create("loaded");
        db.execute(10L, spec, "BEGIN");
        db.execute(11L, spec, "INSERT INTO loaded VALUES (1)");
        db.loadSchema(spec, false);
        db.execute(12L, spec, "INSERT INTO loaded VALUES (2)");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 12L, WAIT); // behind the load's turn
        assertThat(schemas.of("quest").tables()).as("not loaded inside the transaction").isEmpty();
        db.execute(13L, spec, "COMMIT");

        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 13L, WAIT);
        await("the schema").atMost(WAIT).until(() -> !schemas.of("quest").tables().isEmpty());
        assertThat(schemas.of("quest").tables()).extracting(Schema.Table::name).contains("loaded");
        assertThat(sink.of(Intent.Notify.class)).isEmpty();
        assertThat(idsBehindAMarker("loaded")).containsExactlyInAnyOrder("1", "2", "99");
    }

    /// A schema load asked while another waits for the end of the user's transaction takes its place: it loads the
    /// table after the commit, and shows the tree the first was asked to show.
    @Test
    void aSchemaLoadTakesThePlaceOfTheOneThatWaits() throws Exception {
        create("replaced");
        db.execute(60L, spec, "BEGIN");
        db.execute(61L, spec, "INSERT INTO replaced VALUES (1)");
        db.loadSchema(spec, true);
        db.loadSchema(spec, false);
        db.execute(62L, spec, "COMMIT");

        sink.await(Intent.ShowView.class, WAIT);
        assertThat(schemas.of("quest").tables()).extracting(Schema.Table::name).contains("replaced");
        assertThat(sink.of(Intent.Notify.class)).isEmpty();
        assertThat(idsBehindAMarker("replaced")).containsExactlyInAnyOrder("1", "99");
    }

    /// A schema load that waits for the end of a transaction is answered by the adapter's close: none is left behind.
    @Test
    void aSchemaLoadThatWaitsEndsWithTheAdapter() throws Exception {
        create("closing");
        db.execute(15L, spec, "BEGIN");
        db.loadSchema(spec, false);
        db.execute(16L, spec, "INSERT INTO closing VALUES (1)");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 16L, WAIT);
        db.close();

        assertThat(sink.of(Intent.Notify.class)).as("the load's failure, told once").hasSize(1);
        assertThat(db.laneCount()).isZero();
    }

    /// The user's statement fails between two inserts: the server keeps the second alone, so the commit is told as
    /// failed and says so. The next transaction commits as completed.
    @Test
    void aCommitAfterAFailedStatementSaysWhatIsKept() throws Exception {
        create("halved");
        db.execute(20L, spec, "BEGIN");
        db.execute(21L, spec, "INSERT INTO halved VALUES (1)");
        db.execute(22L, spec, "SELECT * FROM never_made");
        db.execute(23L, spec, "INSERT INTO halved VALUES (2)");
        db.execute(24L, spec, "COMMIT");
        final Intent.SqlFailed told = sink.await(Intent.SqlFailed.class, f -> f.requestId() == 24L, WAIT);

        assertThat(told.message()).contains("drops what was written before", "keeps what was written after");
        db.execute(25L, spec, "BEGIN");
        db.execute(26L, spec, "INSERT INTO halved VALUES (3)");
        db.execute(27L, spec, "COMMIT");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 27L, WAIT);
        assertThat(idsBehindAMarker("halved")).containsExactlyInAnyOrder("2", "3", "99");
    }

    /// The user rolls back after a failed statement: told as completed, and the commit of the next transaction too.
    @Test
    void aRollbackAfterAFailedStatementIsCompleted() throws Exception {
        create("rolled");
        db.execute(30L, spec, "BEGIN");
        db.execute(31L, spec, "INSERT INTO rolled VALUES (1)");
        db.execute(32L, spec, "SELECT * FROM never_made");
        db.execute(33L, spec, "ROLLBACK");
        db.execute(34L, spec, "BEGIN");
        db.execute(35L, spec, "COMMIT");

        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 33L, WAIT);
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 35L, WAIT);
        assertThat(idsBehindAMarker("rolled")).containsExactly("99");
    }

    /// A transaction an agent began takes the agent's insert, its description and its commit.
    @Test
    void anAgentsOwnTransactionTakesItsStatements() throws Exception {
        create("owned");
        answer("BEGIN");
        answer("INSERT INTO owned VALUES (1)");
        assertThat(db.describe(spec, "owned").get(WAIT.toSeconds(), TimeUnit.SECONDS).rows()).isNotEmpty();
        answer("COMMIT");

        assertThat(idsBehindAMarker("owned")).containsExactlyInAnyOrder("1", "99");
    }

    private CompletableFuture<QueryPort.Rows> ask(final String question, final String table) {
        return switch (question) {
            case "query" -> db.query(spec, "SELECT * FROM " + table, 10);
            case "failing query" -> db.query(spec, "SELECT * FROM never_made", 10);
            case "description" -> db.describe(spec, table);
            default -> db.describe(spec, "never_made");
        };
    }

    private void create(final String table) throws Exception {
        answer("CREATE TABLE " + table + " (id int)");
    }

    private QueryPort.Rows answer(final String sql) throws Exception {
        return db.query(spec, sql, 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);
    }

    /// The table's ids once it shows a row 99 written now: the server applies a commit after it answered it, in order,
    /// so what a commit before this kept is there too.
    private List<String> idsBehindAMarker(final String table) throws Exception {
        answer("INSERT INTO " + table + " VALUES (99)");
        return await("the marker").atMost(WAIT).until(() -> answer("SELECT id FROM " + table).rows().stream()
                .map(List::getFirst).toList(), ids -> ids.contains("99"));
    }
}
