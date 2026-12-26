package dev.marregui.comando.db;

import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Types;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.result.ColumnKind;

import static org.assertj.core.api.Assertions.assertThat;

/// [ColumnarResult] lets readers on other threads read the rows below the count while the writer appends and grows
/// its chunk tables.
class ColumnarResultTest {

    private static final int ROWS = ColumnarResult.CHUNK * 20;

    /// The writer appends 20 chunks of rows, growing every column's chunk table from 4 to 32, while a reader reads the
    /// first and the last rows below each count it sees; every value read is the one written. A smoke test, not a
    /// proof of the memory model's ordering: a missing acquire load may pass here on this JIT and this machine.
    @Test
    void aReaderSeesTheRowsBelowTheCountWhileTheWriterGrowsPastFourChunks() throws Exception {
        final ColumnarResult result = ColumnarResult.of(1L, metaData());
        final Rows source = new Rows();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicLong reads = new AtomicLong();
        final Thread reader = Threads.fork("columnar-reader", () -> {
            try {
                int seen = 0;
                while (seen < ROWS) {
                    seen = result.rowCount();
                    if (seen > 0) {
                        check(result, 0);
                        check(result, Math.min(seen - 1, ColumnarResult.CHUNK - 1));
                        check(result, seen - 1);
                        reads.incrementAndGet();
                    }
                }
            } catch (final Throwable t) {
                failure.set(t);
            }
        });
        for (int row = 0; row < ROWS; row++) {
            source.row = row;
            result.append(source.resultSet);
        }
        assertThat(reader.join(Duration.ofSeconds(10))).isTrue();
        assertThat(failure.get()).isNull();
        assertThat(reads.get()).isPositive();
        assertThat(result.rowCount()).isEqualTo(ROWS);
        check(result, ROWS - 1);
    }

    /// A short result reserves only the rows of its first chunk, doubled from 64 as rows arrive, and keeps every value
    /// across each copy; the second chunk is a full one.
    @Test
    void theFirstChunkGrowsByDoublingAndKeepsItsValues() throws Exception {
        final ColumnarResult result = ColumnarResult.of(1L, metaData());
        final Rows source = new Rows();
        final int full = ColumnarResult.CHUNK;
        final int[][] steps = {{1, 64}, {64, 64}, {65, 128}, {1000, 1024}, {full, full}, {full + 1, 2 * full}};
        int row = 0;
        for (final int[] step : steps) {
            for (; row < step[0]; row++) {
                source.row = row;
                result.append(source.resultSet);
            }
            for (int c = 0; c < 3; c++) {
                assertThat(result.capacity(c)).as("rows %d, column %d", step[0], c).isEqualTo(step[1]);
            }
            for (int r = 0; r < row; r++) {
                check(result, r);
            }
        }
    }

    /// A timestamp or date outside what a long of microseconds holds, infinity included, shows the driver's text and
    /// sorts past every other value on its side; it has no place on a plot. The cells around it keep their values.
    @Test
    void aTimestampOutsideTheMicrosecondRangeShowsTheDriversText() throws Exception {
        final ColumnarResult result = ColumnarResult.of(1L, columns(
                new int[]{Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE, Types.DATE}, "timestamp", "timestamptz",
                "date"));
        result.append(row(Map.of(1, LocalDateTime.MAX, 2, OffsetDateTime.MIN, 3, LocalDate.of(300_000, 1, 2)),
                Map.of(1, "infinity", 2, "-infinity", 3, "300000-01-02")));
        result.append(row(Map.of(1, LocalDateTime.of(1970, 1, 1, 0, 0, 1), 2, OffsetDateTime.MAX,
                3, LocalDate.of(1970, 1, 2)), Map.of(2, "infinity")));

        assertThat(result.getText(0, 0)).isEqualTo("infinity");
        assertThat(result.getText(0, 1)).isEqualTo("-infinity");
        assertThat(result.getText(0, 2)).isEqualTo("300000-01-02");
        assertThat(result.getText(1, 0)).isEqualTo("1970-01-01T00:00:01.000000Z");
        assertThat(result.getText(1, 1)).isEqualTo("infinity");
        assertThat(result.getMicros(1, 2)).isEqualTo(86_400_000_000L);
        assertThat(result.timestampKey(0, 0)).isGreaterThan(result.timestampKey(1, 0));
        assertThat(result.timestampKey(0, 1)).isLessThan(0L);
        assertThat(result.numeric(0, 0)).isNaN();
        assertThat(result.numeric(1, 0)).isEqualTo(1_000.0);
    }

    /// `bool` and `bit(1)` are booleans; a longer bit string, which the driver reports under the same JDBC type, is
    /// text and shows every bit.
    @Test
    void aBitStringIsTextAndABitIsABoolean() throws Exception {
        final ColumnarResult result = ColumnarResult.of(1L,
                columns(new int[]{Types.BIT, Types.BIT, Types.BIT}, "bool", "bit", "bit(8)"));
        result.append(row(Map.of(1, true, 2, true), Map.of(3, "00000101")));

        assertThat(result.kind(0)).isEqualTo(ColumnKind.BOOLEAN);
        assertThat(result.kind(1)).isEqualTo(ColumnKind.BOOLEAN);
        assertThat(result.kind(2)).isEqualTo(ColumnKind.TEXT);
        assertThat(result.getBoolean(0, 1)).isTrue();
        assertThat(result.getText(0, 2)).isEqualTo("00000101");
    }

    /// A `numeric` or `decimal` column is a number that keeps the driver's text, trailing zeros and digits past a
    /// double included; it plots through a double, `NaN` and infinity as such, and a NULL stays a NULL.
    @Test
    void aDecimalKeepsItsTextAndPlotsAsADouble() throws Exception {
        final ColumnarResult result = ColumnarResult.of(1L,
                columns(new int[]{Types.NUMERIC, Types.DECIMAL}, "numeric", "decimal"));
        result.append(row(Map.of(), Map.of(1, "9007199254740993.10", 2, "-Infinity")));
        result.append(row(Map.of(), Map.of(1, "NaN")));

        assertThat(result.isNumeric(0)).isTrue();
        assertThat(result.isNumeric(1)).isTrue();
        assertThat(result.getText(0, 0)).isEqualTo("9007199254740993.10");
        assertThat(result.numeric(0, 0)).isEqualTo(9007199254740993.10);
        assertThat(result.numeric(0, 1)).isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(result.numeric(1, 0)).isNaN();
        assertThat(result.isNull(1, 1)).isTrue();
        assertThat(result.getText(1, 1)).isNull();
    }

    /** Columns of these JDBC types and type names; {@code name(n)} is the type {@code name} of precision n, else 1. */
    private static ResultSetMetaData columns(final int[] types, final String... typeNames) {
        return (ResultSetMetaData) Proxy.newProxyInstance(ColumnarResultTest.class.getClassLoader(),
                new Class<?>[]{ResultSetMetaData.class}, (_, method, args) -> {
                    final String type = args == null ? "" : typeNames[(Integer) args[0] - 1];
                    final int open = type.indexOf('(');
                    return switch (method.getName()) {
                        case "getColumnCount" -> types.length;
                        case "getColumnLabel" -> "c" + args[0];
                        case "getColumnTypeName" -> open < 0 ? type : type.substring(0, open);
                        case "getColumnType" -> types[(Integer) args[0] - 1];
                        case "getPrecision" ->
                                open < 0 ? 1 : Integer.parseInt(type.substring(open + 1, type.length() - 1));
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
                });
    }

    /** A row by column number: {@code getString} answers from {@code texts}, the other reads from {@code values}. */
    private static ResultSet row(final Map<Integer, Object> values, final Map<Integer, String> texts) {
        return (ResultSet) Proxy.newProxyInstance(ColumnarResultTest.class.getClassLoader(),
                new Class<?>[]{ResultSet.class}, (_, method, args) -> switch (method.getName()) {
                    case "getObject", "getBoolean" -> values.get((Integer) args[0]);
                    case "getString" -> texts.get((Integer) args[0]);
                    case "wasNull" -> false;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /** Asserts the values of {@code row} as {@link Rows} writes them. */
    private static void check(final ColumnarResult result, final int row) {
        if (result.getLong(row, 0) != row || result.getDouble(row, 1) != row * 0.5) {
            throw new AssertionError("unexpected numbers [row=" + row + ", id=" + result.getLong(row, 0)
                    + ", half=" + result.getDouble(row, 1) + ']');
        }
        final boolean nullText = row % 7 == 0;
        if (result.isNull(row, 2) != nullText || !nullText && !result.getText(row, 2).equals("r" + row)) {
            throw new AssertionError("unexpected label [row=" + row + ", label=" + result.getText(row, 2) + ']');
        }
    }

    private static ResultSetMetaData metaData() {
        final String[] names = {"id", "half", "label"};
        final int[] types = {Types.BIGINT, Types.DOUBLE, Types.VARCHAR};
        return (ResultSetMetaData) Proxy.newProxyInstance(ColumnarResultTest.class.getClassLoader(),
                new Class<?>[]{ResultSetMetaData.class}, (_, method, args) -> switch (method.getName()) {
                    case "getColumnCount" -> names.length;
                    case "getColumnLabel" -> names[(Integer) args[0] - 1];
                    case "getColumnTypeName" -> "t" + types[(Integer) args[0] - 1];
                    case "getColumnType" -> types[(Integer) args[0] - 1];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /** A result set whose current row is {@link #row}: the id, half of it, and a label, SQL NULL every 7th row. */
    private static final class Rows {

        private int row;
        private boolean lastNull;
        private final ResultSet resultSet = (ResultSet) Proxy.newProxyInstance(
                ColumnarResultTest.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                (_, method, args) -> switch (method.getName()) {
                    case "getLong" -> {
                        lastNull = false;
                        yield (long) row;
                    }
                    case "getDouble" -> {
                        lastNull = false;
                        yield row * 0.5;
                    }
                    case "getString" -> {
                        lastNull = row % 7 == 0;
                        yield lastNull ? null : "r" + row;
                    }
                    case "wasNull" -> lastNull;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
