package dev.marregui.comando.db;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.stream.Collectors;

import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;

import dev.marregui.comando.core.result.ColumnKind;
import dev.marregui.comando.core.result.Formats;
import dev.marregui.comando.core.result.ResultView;

/**
 * A cdb result as the grid, plots and Claude read results: the result's own pages, no copy. Complete when it is
 * made, so every row below {@link #rowCount()} is there for any thread from the start.
 */
final class CdbResultView implements ResultView {

    private static final long NANOS_PER_MICRO = 1_000L;

    private final ColumnKind[] kinds;
    // a TIMESTAMP_NS column: read in microseconds like any timestamp, shown with its nine digits
    private final boolean[] nanos;
    private final long requestId;
    private final CdbResult result;

    CdbResultView(final long requestId, final CdbResult result) {
        this.requestId = requestId;
        this.result = result;
        kinds = new ColumnKind[result.columnCount()];
        nanos = new boolean[kinds.length];
        for (int c = 0; c < kinds.length; c++) {
            kinds[c] = kindOf(result.type(c));
            nanos[c] = result.type(c) == CdbType.TIMESTAMP_NS;
        }
    }

    @Override
    public long requestId() {
        return requestId;
    }

    @Override
    public int columnCount() {
        return kinds.length;
    }

    @Override
    public String columnName(final int column) {
        return result.columnName(column);
    }

    @Override
    public ColumnKind kind(final int column) {
        return kinds[column];
    }

    @Override
    public String typeName(final int column) {
        return result.type(column).sqlName();
    }

    @Override
    public int rowCount() {
        return result.rowCount();
    }

    @Override
    public boolean isNull(final int row, final int column) {
        checkRow(row);
        return result.isNull(row, column);
    }

    /**
     * A LONG or TIMESTAMP column's value, a TIMESTAMP_NS one's in microseconds, floored, as every timestamp kind is
     * read; a BOOLEAN column's as 1 or 0, as {@link ColumnarResult} keeps it.
     */
    @Override
    public long getLong(final int row, final int column) {
        checkRow(row);
        if (kinds[column] == ColumnKind.BOOLEAN) {
            return result.getBoolean(row, column) ? 1L : 0L;
        }
        final long value = result.getLong(row, column);
        return nanos[column] && !result.isNull(row, column) ? Math.floorDiv(value, NANOS_PER_MICRO) : value;
    }

    /** A TIMESTAMP_NS cell's nanoseconds, so cells of one microsecond order and count apart; else its microseconds. */
    @Override
    public long timestampKey(final int row, final int column) {
        checkRow(row);
        return nanos[column] ? result.getLong(row, column) : getMicros(row, column);
    }

    /** As {@link ResultView#format}, with a TIMESTAMP_NS column's three digits past the microsecond. */
    @Override
    public void format(final int row, final int column, final StringBuilder sink) {
        if (!nanos[column] || isNull(row, column)) {
            ResultView.super.format(row, column, sink);
            return;
        }
        final long value = result.getLong(row, column);
        Formats.appendMicrosUtc(sink, Math.floorDiv(value, NANOS_PER_MICRO));
        final int beyond = (int) Math.floorMod(value, NANOS_PER_MICRO);
        sink.setLength(sink.length() - 1);
        sink.append((char) ('0' + beyond / 100)).append((char) ('0' + beyond / 10 % 10))
                .append((char) ('0' + beyond % 10)).append('Z');
    }

    /** A DOUBLE column's value; another column's {@link #getLong} widened, as {@link ColumnarResult} reads it. */
    @Override
    public double getDouble(final int row, final int column) {
        checkRow(row);
        if (kinds[column] != ColumnKind.DOUBLE) {
            return getLong(row, column);
        }
        return result.getDouble(row, column);
    }

    @Override
    public boolean getBoolean(final int row, final int column) {
        checkRow(row);
        return result.getBoolean(row, column);
    }

    /**
     * A text column's value, a UUID, an array or bytes as the PG wire writes it, so both routes to a cdb show one
     * text; any other column's display text, as {@link ColumnarResult} gives it.
     */
    @Override
    public String getText(final int row, final int column) {
        checkRow(row);
        if (kinds[column] != ColumnKind.TEXT) {
            final StringBuilder sb = new StringBuilder();
            format(row, column, sb);
            return sb.toString();
        }
        if (result.isNull(row, column)) {
            return null;
        }
        return switch (result.type(column)) {
            case UUID -> result.getUuid(row, column).toString();
            // a NULL element is its type's sentinel: NaN, or the smallest long
            case DOUBLE_ARRAY -> Arrays.stream(result.getDoubleArray(row, column))
                    .mapToObj(value -> Double.isNaN(value) ? "NULL" : Double.toString(value))
                    .collect(Collectors.joining(",", "{", "}"));
            case LONG_ARRAY -> Arrays.stream(result.getLongArray(row, column))
                    .mapToObj(value -> value == Long.MIN_VALUE ? "NULL" : Long.toString(value))
                    .collect(Collectors.joining(",", "{", "}"));
            case BINARY -> "\\x" + HexFormat.of().formatHex(result.getBinary(row, column));
            default -> result.getText(row, column);
        };
    }

    /** The storage class a column of {@code type} is read as: text for all but numbers, timestamps and BOOLEAN. */
    static ColumnKind kindOf(final CdbType type) {
        return switch (type) {
            case BOOLEAN -> ColumnKind.BOOLEAN;
            case LONG -> ColumnKind.LONG;
            case DOUBLE -> ColumnKind.DOUBLE;
            case TIMESTAMP, TIMESTAMP_NS -> ColumnKind.TIMESTAMP;
            case SYMBOL, VARCHAR, JSON, UUID, BINARY, DOUBLE_ARRAY, LONG_ARRAY -> ColumnKind.TEXT;
        };
    }

    private void checkRow(final int row) {
        if (row < 0 || row >= result.rowCount()) {
            throw new IndexOutOfBoundsException("row out of range [row=" + row + ", rows=" + result.rowCount() + ']');
        }
    }
}
