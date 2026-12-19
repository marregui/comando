package dev.marregui.comando.ui.panels.lower;

import java.util.Locale;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.testkit.States;

import static org.assertj.core.api.Assertions.assertThat;

/// The words [ResultsView] shows for a run.
/// - a DDL run reads "Done."; a DML run counts the rows it changed
/// - a running statement shows its elapsed time; a block's note ends the status line
/// - a failed run reads "failed" whatever the default locale
class ResultsViewTextsTest {

    private static final PanelId P = States.P1;

    /// A DDL run's done text is "Done." with no row count in the status line; an INSERT of 100,000 rows reads
    /// "100,000 rows changed" in both the done text and the status line.
    @Test
    void aDdlStatementIsDoneAndADmlCountsItsRowsInBothPlaces() {
        final SqlRun ddl = SqlRun.queued(1, P, "local", "CREATE TABLE t (x INT)").started(1)
                .completed(0, 0, false, 1, 0, 1);
        assertThat(ResultsView.doneText(ddl)).isEqualTo("Done.");
        assertThat(ResultsView.statusLine(ddl)).doesNotContain("0 rows");
        final SqlRun insert = SqlRun.queued(2, P, "local", "INSERT INTO t SELECT x FROM long_sequence(100000)")
                .started(1).completed(0, 100_000, false, 1, 0, 1);
        assertThat(ResultsView.doneText(insert)).isEqualTo("100,000 rows changed");
        assertThat(ResultsView.statusLine(insert)).contains("100,000 rows changed").doesNotContain("· 0 rows");
    }

    /// A run started at 10 s shows "Running on local · 12 s" at 22 s, and a run carrying a block note ends its status
    /// line with that note.
    @Test
    void aRunningStatementShowsItsElapsedTimeAndABlockItsNote() {
        final SqlRun run = SqlRun.queued(1, P, "local", "SELECT 1").started(10_000);
        assertThat(ResultsView.runningText(run, 22_000)).isEqualTo("Running on local · 12 s");
        final SqlRun noted = run.completed(1, -1, false, 1, 0, 1)
                .withNote("statement 2 of the block failed: boom", true);
        assertThat(ResultsView.statusLine(noted)).endsWith("statement 2 of the block failed: boom");
    }

    /// A failed run's status line reads "failed" under a Turkish default locale too, whose lower case of `I` is a
    /// dotless `ı`.
    @Test
    void aFailedRunReadsFailedWhateverTheDefaultLocale() {
        final Locale before = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            final SqlRun failed = SqlRun.queued(1, P, "local", "SELECT 1").started(1).failed("boom", 1);
            assertThat(ResultsView.statusLine(failed)).startsWith("local · failed");
        } finally {
            Locale.setDefault(before);
        }
    }
}
