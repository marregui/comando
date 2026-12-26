package dev.marregui.comando.db;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Array;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.result.ColumnKind;
import dev.marregui.comando.core.result.ResultView;

/**
 * Rows of one run stored by column in primitive chunks: no boxed value and no row object per cell.
 *
 * <p>One writer (the connection's lane thread) appends; readers (the EDT, plots) read rows below
 * {@link #rowCount()}. The writer fills a row's cells, then publishes the new count through a volatile
 * write, so a reader that read the count sees every cell and chunk below it. A column's chunk table is replaced
 * when it grows, and a reader can meet a table grown for a row past the count it read: the writer stores a grown
 * table with a release store and readers load it with an acquire load, so the reader sees the table's copied
 * chunks.</p>
 *
 * <p>Every chunk holds {@link #CHUNK} rows except the first, which starts at {@link #FIRST_CHUNK} rows and doubles
 * up to {@link #CHUNK}, so a short wide result does not reserve {@link #CHUNK} cells per column. A grown first
 * chunk is a copy: the writer stores it in its slot with a release store and readers load every slot with an acquire
 * load, so a reader that meets a copy made for a row past the count it read sees the cells copied into it.</p>
 *
 * <p>A timestamp or date a long of microseconds cannot hold, {@code infinity} included, is kept as the largest or
 * smallest long, so it sorts past the rest, beside the driver's text, which is what it shows.</p>
 */
public final class ColumnarResult implements ResultView {

    static final int CHUNK_BITS = 14;
    static final int CHUNK = 1 << CHUNK_BITS;
    // one long of null bits; sizing only: up to 8 copies before the first chunk is full
    static final int FIRST_CHUNK = 64;
    private static final int MASK = CHUNK - 1;
    private static final VarHandle LONG_TABLE = MethodHandles.arrayElementVarHandle(long[][][].class);
    private static final VarHandle DOUBLE_TABLE = MethodHandles.arrayElementVarHandle(double[][][].class);
    private static final VarHandle TEXT_TABLE = MethodHandles.arrayElementVarHandle(String[][][].class);
    private static final VarHandle LONG_SLOT = MethodHandles.arrayElementVarHandle(long[][].class);
    private static final VarHandle DOUBLE_SLOT = MethodHandles.arrayElementVarHandle(double[][].class);
    private static final VarHandle TEXT_SLOT = MethodHandles.arrayElementVarHandle(String[][].class);

    private final long requestId;
    private final String[] names;
    private final String[] typeNames;
    private final ColumnKind[] kinds;
    private final int[] sqlTypes;
    private final long[][][] longs;      // [column][chunk][row]; LONG, BOOLEAN, TIMESTAMP
    private final double[][][] doubles;  // [column][chunk][row]; DOUBLE
    // [column][chunk][row]; DECIMAL and TEXT, null for SQL NULL; TIMESTAMP, see farText
    private final String[][][] texts;
    private final long[][][] nulls;      // [column][chunk][row / 64]; bit set for SQL NULL
    /** Written by the connection's lane thread after a row's cells; read by the EDT and the plots before any cell. */
    private volatile int rowCount;

    private ColumnarResult(
            final long requestId,
            final String[] names,
            final String[] typeNames,
            final ColumnKind[] kinds,
            final int[] sqlTypes
    ) {
        this.requestId = requestId;
        this.names = names;
        this.typeNames = typeNames;
        this.kinds = kinds;
        this.sqlTypes = sqlTypes;
        final int n = names.length;
        longs = new long[n][][];
        doubles = new double[n][][];
        texts = new String[n][][];
        nulls = new long[n][][];
        for (int c = 0; c < n; c++) {
            switch (kinds[c]) {
                case LONG, BOOLEAN, TIMESTAMP -> longs[c] = new long[4][];
                case DOUBLE -> doubles[c] = new double[4][];
                case DECIMAL, TEXT -> texts[c] = new String[4][];
            }
            nulls[c] = new long[4][];
        }
    }

    public static ColumnarResult of(final long requestId, final ResultSetMetaData md) throws SQLException {
        final int n = md.getColumnCount();
        final String[] names = new String[n];
        final String[] typeNames = new String[n];
        final ColumnKind[] kinds = new ColumnKind[n];
        final int[] sqlTypes = new int[n];
        for (int c = 0; c < n; c++) {
            names[c] = md.getColumnLabel(c + 1);
            typeNames[c] = md.getColumnTypeName(c + 1);
            sqlTypes[c] = sqlType(md.getColumnType(c + 1), typeNames[c]);
            if (sqlTypes[c] == Types.BIT && !"bool".equalsIgnoreCase(typeNames[c]) && md.getPrecision(c + 1) != 1) {
                sqlTypes[c] = Types.VARCHAR; // a bit string: one boolean cannot hold its bits, its text shows them
            }
            kinds[c] = kindOf(sqlTypes[c]);
        }
        return new ColumnarResult(requestId, names, typeNames, kinds, sqlTypes);
    }

    @Override
    public long requestId() {
        return requestId;
    }

    @Override
    public int columnCount() {
        return names.length;
    }

    @Override
    public String columnName(final int column) {
        return names[column];
    }

    @Override
    public ColumnKind kind(final int column) {
        return kinds[column];
    }

    @Override
    public String typeName(final int column) {
        return typeNames[column];
    }

    @Override
    public int rowCount() {
        return rowCount;
    }

    @Override
    public boolean isNull(final int row, final int column) {
        checkRow(row);
        final int at = row & MASK;
        return (readChunk(longTable(nulls, column), row)[at >>> 6] & (1L << (at & 63))) != 0;
    }

    @Override
    public long getLong(final int row, final int column) {
        checkRow(row);
        return readChunk(longTable(longs, column), row)[row & MASK];
    }

    @Override
    public double getDouble(final int row, final int column) {
        checkRow(row);
        if (kinds[column] != ColumnKind.DOUBLE) {
            return getLong(row, column);
        }
        final double[][] table = (double[][]) DOUBLE_TABLE.getAcquire(doubles, column);
        return ((double[]) DOUBLE_SLOT.getAcquire(table, row >>> CHUNK_BITS))[row & MASK];
    }

    @Override
    public boolean getBoolean(final int row, final int column) {
        return getLong(row, column) != 0L;
    }

    @Override
    public String getText(final int row, final int column) {
        checkRow(row);
        if (kinds[column] != ColumnKind.TEXT && kinds[column] != ColumnKind.DECIMAL) {
            final StringBuilder sb = new StringBuilder();
            format(row, column, sb);
            return sb.toString();
        }
        final String[][] table = (String[][]) TEXT_TABLE.getAcquire(texts, column);
        return ((String[]) TEXT_SLOT.getAcquire(table, row >>> CHUNK_BITS))[row & MASK];
    }

    @Override
    public void format(final int row, final int column, final StringBuilder sink) {
        final String far = farText(row, column);
        if (far == null) {
            ResultView.super.format(row, column, sink);
        } else {
            sink.append(far);
        }
    }

    @Override
    public double numeric(final int row, final int column) {
        return farText(row, column) == null ? ResultView.super.numeric(row, column) : Double.NaN;
    }

    /**
     * The JDBC type a column is read as. The PostgreSQL driver reports a {@code timestamptz} column as
     * {@link Types#TIMESTAMP} and refuses to read it as a {@code LocalDateTime}, so the type name decides.
     */
    static int sqlType(final int reported, final String typeName) {
        return reported == Types.TIMESTAMP && "timestamptz".equalsIgnoreCase(typeName)
                ? Types.TIMESTAMP_WITH_TIMEZONE
                : reported;
    }

    static ColumnKind kindOf(final int sqlType) {
        return switch (sqlType) {
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> ColumnKind.LONG;
            case Types.REAL, Types.FLOAT, Types.DOUBLE -> ColumnKind.DOUBLE;
            case Types.NUMERIC, Types.DECIMAL -> ColumnKind.DECIMAL;
            case Types.BOOLEAN, Types.BIT -> ColumnKind.BOOLEAN;
            case Types.DATE, Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> ColumnKind.TIMESTAMP;
            default -> ColumnKind.TEXT;
        };
    }

    /** Appends the result set's current row. Writer thread only. */
    void append(final ResultSet rs) throws SQLException {
        final int row = rowCount;
        final int chunk = row >>> CHUNK_BITS;
        final int at = row & MASK;
        for (int c = 0; c < names.length; c++) {
            final int col = c + 1;
            boolean isNull;
            switch (kinds[c]) {
                case LONG -> {
                    final long v = rs.getLong(col);
                    isNull = rs.wasNull();
                    longChunk(c, chunk, at)[at] = v;
                }
                case DOUBLE -> {
                    final double v = rs.getDouble(col);
                    isNull = rs.wasNull();
                    doubleChunk(c, chunk, at)[at] = v;
                }
                case BOOLEAN -> {
                    final boolean v = rs.getBoolean(col);
                    isNull = rs.wasNull();
                    longChunk(c, chunk, at)[at] = v ? 1L : 0L;
                }
                case TIMESTAMP -> {
                    final long v = readMicros(rs, col, sqlTypes[c]);
                    isNull = rs.wasNull();
                    longChunk(c, chunk, at)[at] = v;
                    if (isFar(v)) {
                        farChunk(c, chunk, at)[at] = rs.getString(col);
                    }
                }
                default -> {
                    final String v = rs.getString(col);
                    isNull = v == null;
                    textChunk(c, chunk, at)[at] = v;
                }
            }
            final long[] bits = nullChunk(c, chunk, at);
            if (isNull) {
                bits[at >>> 6] |= 1L << (at & 63);
            }
        }
        rowCount = row + 1;
    }

    /** The cells allocated for {@code column}, null bits not counted. */
    @TestOnly
    int capacity(final int column) {
        final Object[] table = switch (kinds[column]) {
            case LONG, BOOLEAN, TIMESTAMP -> longTable(longs, column);
            case DOUBLE -> (Object[]) DOUBLE_TABLE.getAcquire(doubles, column);
            case DECIMAL, TEXT -> (Object[]) TEXT_TABLE.getAcquire(texts, column);
        };
        int cells = 0;
        for (final Object chunk : table) {
            if (chunk != null) {
                cells += Array.getLength(chunk);
            }
        }
        return cells;
    }

    /** The cell's epoch microseconds, 0 for SQL NULL; the largest or smallest long when no long holds them. */
    private static long readMicros(final ResultSet rs, final int col, final int sqlType) throws SQLException {
        switch (sqlType) {
            case Types.TIMESTAMP_WITH_TIMEZONE -> {
                final OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
                return t == null ? 0L : micros(t.toEpochSecond(), t.getNano());
            }
            case Types.DATE -> {
                final LocalDate d = rs.getObject(col, LocalDate.class);
                return d == null ? 0L : micros(d.toEpochDay() * 86_400L, 0); // within a long for every LocalDate
            }
            default -> {
                final LocalDateTime t = rs.getObject(col, LocalDateTime.class);
                return t == null ? 0L : micros(t.toEpochSecond(ZoneOffset.UTC), t.getNano());
            }
        }
    }

    private static long micros(final long epochSecond, final int nano) {
        try {
            return Math.addExact(Math.multiplyExact(epochSecond, 1_000_000L), nano / 1_000);
        } catch (final ArithmeticException _) {
            return epochSecond < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
    }

    /** Whether a TIMESTAMP cell's value stands for a time past what a long of microseconds holds. */
    private static boolean isFar(final long micros) {
        return micros == Long.MAX_VALUE || micros == Long.MIN_VALUE;
    }

    /** The rows a chunk is allocated for to hold the row at {@code at}: the first doubles, the rest are full. */
    private static int chunkRows(final int chunk, final int at) {
        return chunk == 0 ? Math.max(FIRST_CHUNK, Integer.highestOneBit(at) << 1) : CHUNK;
    }

    /** A column's chunk table as a reader loads it: after the count, with an acquire load. */
    private static long[][] longTable(final long[][][] tables, final int column) {
        return (long[][]) LONG_TABLE.getAcquire(tables, column);
    }

    /** The chunk of {@code row} as a reader loads it, with an acquire load: the first chunk is replaced as it grows. */
    private static long[] readChunk(final long[][] table, final int row) {
        return (long[]) LONG_SLOT.getAcquire(table, row >>> CHUNK_BITS);
    }

    /** The text chunk of a TIMESTAMP column, whose table is made for the first far cell. */
    private String[] farChunk(final int c, final int chunk, final int at) {
        final String[][] table = texts[c];
        if (table == null || chunk >= table.length) {
            // as large as the column's longs, which already hold this row
            TEXT_TABLE.setRelease(texts, c, table == null ? new String[longs[c].length][]
                    : Arrays.copyOf(table, longs[c].length));
        }
        return textChunk(c, chunk, at);
    }

    /** The driver's text of a TIMESTAMP cell past the range of a long of microseconds; null for any other cell. */
    private String farText(final int row, final int column) {
        if (kinds[column] != ColumnKind.TIMESTAMP || !isFar(getLong(row, column))) {
            return null;
        }
        final String[][] table = (String[][]) TEXT_TABLE.getAcquire(texts, column);
        return ((String[]) TEXT_SLOT.getAcquire(table, row >>> CHUNK_BITS))[row & MASK];
    }

    private long[] longChunk(final int c, final int chunk, final int at) {
        long[][] table = longs[c];
        if (chunk == table.length) {
            // no overflow: a row is an int, so a table never needs more than 2^(31 - CHUNK_BITS) = 2^17 slots
            table = Arrays.copyOf(table, table.length * 2);
            LONG_TABLE.setRelease(longs, c, table);
        }
        long[] a = table[chunk];
        if (a == null || at >= a.length) {
            final int rows = chunkRows(chunk, at);
            a = a == null ? new long[rows] : Arrays.copyOf(a, rows);
            LONG_SLOT.setRelease(table, chunk, a);
        }
        return a;
    }

    private double[] doubleChunk(final int c, final int chunk, final int at) {
        double[][] table = doubles[c];
        if (chunk == table.length) {
            // no overflow: a row is an int, so a table never needs more than 2^(31 - CHUNK_BITS) = 2^17 slots
            table = Arrays.copyOf(table, table.length * 2);
            DOUBLE_TABLE.setRelease(doubles, c, table);
        }
        double[] a = table[chunk];
        if (a == null || at >= a.length) {
            final int rows = chunkRows(chunk, at);
            a = a == null ? new double[rows] : Arrays.copyOf(a, rows);
            DOUBLE_SLOT.setRelease(table, chunk, a);
        }
        return a;
    }

    private String[] textChunk(final int c, final int chunk, final int at) {
        String[][] table = texts[c];
        if (chunk == table.length) {
            // no overflow: a row is an int, so a table never needs more than 2^(31 - CHUNK_BITS) = 2^17 slots
            table = Arrays.copyOf(table, table.length * 2);
            TEXT_TABLE.setRelease(texts, c, table);
        }
        String[] a = table[chunk];
        if (a == null || at >= a.length) {
            final int rows = chunkRows(chunk, at);
            a = a == null ? new String[rows] : Arrays.copyOf(a, rows);
            TEXT_SLOT.setRelease(table, chunk, a);
        }
        return a;
    }

    private long[] nullChunk(final int c, final int chunk, final int at) {
        long[][] table = nulls[c];
        if (chunk == table.length) {
            // no overflow: a row is an int, so a table never needs more than 2^(31 - CHUNK_BITS) = 2^17 slots
            table = Arrays.copyOf(table, table.length * 2);
            LONG_TABLE.setRelease(nulls, c, table);
        }
        long[] a = table[chunk];
        if (a == null || at >>> 6 >= a.length) {
            final int words = chunkRows(chunk, at) >>> 6;
            a = a == null ? new long[words] : Arrays.copyOf(a, words);
            LONG_SLOT.setRelease(table, chunk, a);
        }
        return a;
    }

    private void checkRow(final int row) {
        if (row < 0 || row >= rowCount) {
            throw new IndexOutOfBoundsException("row out of range [row=" + row + ", rows=" + rowCount + ']');
        }
    }
}
