package dev.marregui.comando.db;

import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;

import dev.marregui.comando.core.result.ResultView;

/** A real {@link ColumnarResult} for tests outside its package, filled through the JDBC calls a run makes. */
public final class StoredRows {

    private StoredRows() {
    }

    /** One column of the JDBC type {@code sqlType} holding {@code cells} as the driver gives them; null is SQL NULL. */
    public static ResultView column(final int sqlType, final Object... cells) throws SQLException {
        final ClassLoader loader = StoredRows.class.getClassLoader();
        final ResultSetMetaData md = (ResultSetMetaData) Proxy.newProxyInstance(loader,
                new Class<?>[]{ResultSetMetaData.class}, (_, method, _) -> switch (method.getName()) {
                    case "getColumnCount", "getPrecision" -> 1;
                    case "getColumnLabel" -> "v";
                    case "getColumnTypeName" -> "type" + sqlType;
                    case "getColumnType" -> sqlType;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        final ColumnarResult result = ColumnarResult.of(1L, md);
        for (final Object cell : cells) {
            result.append((ResultSet) Proxy.newProxyInstance(loader, new Class<?>[]{ResultSet.class},
                    (_, method, _) -> switch (method.getName()) {
                        case "getLong" -> cell == null ? (Object) 0L : cell;
                        case "getObject" -> cell;
                        case "getString" -> cell == null ? null : cell.toString();
                        case "wasNull" -> cell == null;
                        default -> throw new UnsupportedOperationException(method.getName());
                    }));
        }
        return result;
    }
}
