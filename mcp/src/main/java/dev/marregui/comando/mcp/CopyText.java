package dev.marregui.comando.mcp;

import java.util.List;

import dev.marregui.comando.core.port.QueryPort;

/**
 * Rows as PostgreSQL COPY text within {@link McpTools#MAX_RESULT_CHARS}: the form the database tools and
 * {@code result_read} and {@code result_stats} answer in.
 */
final class CopyText {

    private CopyText() {
    }

    /**
     * Rows as tab-separated text with a header, clipped to {@link McpTools#MAX_RESULT_CHARS}. Cells and names are in
     * PostgreSQL's COPY text form, so every value reads back unambiguously: SQL NULL is {@code \N}; a backslash,
     * tab, newline and carriage return in a value are {@code \\}, {@code \t}, {@code \n} and {@code \r}.
     */
    static String format(final QueryPort.Rows rows) {
        if (rows.columns().isEmpty()) {
            return rows.updateCount() >= 0 ? rows.updateCount() + " rows changed" : "done";
        }
        final StringBuilder sb = new StringBuilder();
        sb.append(copyClip(copyLine(rows.columns()), McpTools.MAX_RESULT_CHARS)).append('\n');
        final Budget budget = appendRows(sb, rows.rows());
        final int shown = budget.appended();
        sb.append('(').append(shown).append(shown == 1 ? " row" : " rows");
        if (budget.cut()) {
            sb.append(", the last cut at " + McpTools.MAX_RESULT_CHARS / 1024 + " kB");
        }
        if (shown < rows.rows().size() || rows.truncated()) {
            sb.append(", more rows exist; refine the query or raise max_rows");
        }
        return sb.append(')').toString();
    }

    /** One line of COPY text: each cell escaped, SQL NULL as {@code \N}, cells joined by tabs. */
    static String copyLine(final List<String> cells) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                sb.append('\t');
            }
            final String cell = cells.get(i);
            if (cell == null) {
                sb.append("\\N");
                continue;
            }
            for (int k = 0; k < cell.length(); k++) {
                final char ch = cell.charAt(k);
                switch (ch) {
                    case '\\' -> sb.append("\\\\");
                    case '\t' -> sb.append("\\t");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    default -> sb.append(ch);
                }
            }
        }
        return sb.toString();
    }

    /**
     * {@code line} of COPY text cut to {@code max} as {@link McpTools#clip} cuts, never inside an escape: a cut that
     * would leave a lone backslash before the ellipsis drops it, as {@code \N} cut to {@code \…} would read as the text
     * {@code …}.
     */
    static String copyClip(final String line, final int max) {
        final String cut = McpTools.clip(line, max);
        if (cut.length() == line.length()) {
            return cut;
        }
        String head = cut.substring(0, cut.length() - 1);
        int backslashes = 0;
        while (backslashes < head.length() && head.charAt(head.length() - 1 - backslashes) == '\\') {
            backslashes++;
        }
        if (backslashes % 2 == 1) {
            head = head.substring(0, head.length() - 1);
        }
        return head + cut.substring(cut.length() - 1);
    }

    /**
     * Appends {@code rows} to {@code sb} as COPY lines until {@link McpTools#MAX_RESULT_CHARS}: the budget holds for
     * every character, so a line that does not fit is cut, not passed whole, and the lines after it are left out.
     */
    static Budget appendRows(final StringBuilder sb, final List<List<String>> rows) {
        int appended = 0;
        for (final List<String> row : rows) {
            final int room = McpTools.MAX_RESULT_CHARS - sb.length();
            if (room <= 0) {
                return new Budget(appended, false);
            }
            final String line = copyLine(row);
            sb.append(copyClip(line, room)).append('\n');
            appended++;
            if (line.length() > room) {
                return new Budget(appended, true);
            }
        }
        return new Budget(appended, false);
    }

    /** What {@link #appendRows} wrote: the lines appended, and whether the last of them was cut. */
    record Budget(int appended, boolean cut) {
    }
}
