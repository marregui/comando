package dev.marregui.comando.ui.widgets.table;

import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.result.ResultView;
import dev.marregui.comando.db.StoredRows;

import static org.assertj.core.api.Assertions.assertThat;

/// [GridTable#sortedRows] over a stored database result orders each column by its exact value.
/// - a decimal column is ordered by value, not by its text, and past what a double tells apart
/// - whole numbers above 2^53 that share a double keep their order
/// - timestamps are ordered by microsecond, a time past the range of a long after every other
/// - SQL NULL comes after every value
class StoredResultSortTest {

    /// A `numeric` column sorts by value, where its text would put `-20 -3 100 25 9`, and counts as a number, which the
    /// grid aligns right; `NaN` and the infinities come where PostgreSQL puts them, and NULL last.
    @Test
    void aDecimalColumnSortsByValue() throws Exception {
        assertThat(sorted(Types.NUMERIC, "100", "9", "-3", "25", "-20")).containsExactly("-20", "-3", "9", "25", "100");
        assertThat(sorted(Types.DECIMAL, "9007199254740993.10", null, "NaN", "9007199254740993.09", "Infinity",
                "-Infinity", "1.50")).containsExactly("-Infinity", "1.50", "9007199254740993.09",
                "9007199254740993.10", "Infinity", "NaN", "null");
        assertThat(TableSource.of(StoredRows.column(Types.NUMERIC, "1.50")).isNumeric(0)).isTrue();
    }

    /// Neighbours above 2^53, two of which one double stands for, sort by their exact value; so do the ends of a long,
    /// and NULL comes after the largest.
    @Test
    void wholeNumbersAboveTheExactDoublesSortByValue() throws Exception {
        assertThat(sorted(Types.BIGINT, 9_007_199_254_740_995L, 9_007_199_254_740_993L, null, 9_007_199_254_740_992L,
                Long.MAX_VALUE, Long.MAX_VALUE - 1, Long.MIN_VALUE)).containsExactly("-9223372036854775808",
                "9007199254740992", "9007199254740993", "9007199254740995", "9223372036854775806",
                "9223372036854775807", "null");
    }

    /// Two timestamps one microsecond apart in the year 9999, which one double stands for, sort by their microsecond;
    /// a time past the range of a long comes after them, and NULL after that.
    @Test
    void timestampsSortByTheirMicrosecond() throws Exception {
        final LocalDateTime late = LocalDateTime.of(9999, 12, 31, 0, 0, 0, 1_000);
        assertThat(sorted(Types.TIMESTAMP, LocalDateTime.MAX, null, late, late.minusNanos(1_000))).containsExactly(
                "9999-12-31T00:00:00.000000Z", "9999-12-31T00:00:00.000001Z", LocalDateTime.MAX.toString(), "null");
    }

    /** The display texts of one column of {@code cells} in ascending order. */
    private static List<String> sorted(final int sqlType, final Object... cells) throws SQLException {
        final ResultView r = StoredRows.column(sqlType, cells);
        final int[] order = GridTable.sortedRows(TableSource.of(r), 0, r.rowCount(), true, () -> false);
        final List<String> texts = new ArrayList<>();
        final StringBuilder sb = new StringBuilder();
        for (final int row : order) {
            sb.setLength(0);
            r.format(row, 0, sb);
            texts.add(sb.toString());
        }
        return texts;
    }
}
