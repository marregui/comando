package dev.marregui.comando.core.dispatch;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits a block of SQL into its statements at the semicolons outside quotes ({@code '…'}, {@code "…"}), PostgreSQL
 * escape strings ({@code E'…\'…'}), dollar quotes ({@code $$…$$}, {@code $tag$…$tag$}) and comments ({@code --…},
 * {@code /* … *}{@code /}), so the count matches the statements the server runs. A statement that holds only comments
 * or blanks is dropped.
 */
public final class Statements {

    private Statements() {
    }

    /**
     * The index of the line break that ends a {@code --} comment started before {@code from}, or -1 when the text ends
     * first. PostgreSQL's lexer ends the comment at a carriage return as well as at a line feed, so a scanner that
     * waits for {@code \n} alone takes a statement after a lone {@code \r} for comment text the server runs.
     */
    public static int lineCommentEnd(final String sql, final int from) {
        for (int i = from; i < sql.length(); i++) {
            final char c = sql.charAt(i);
            if (c == '\n' || c == '\r') {
                return i;
            }
        }
        return -1;
    }

    /**
     * The index after the block comment that opens at {@code open}, or -1 when the text ends first. Block comments nest
     * in PostgreSQL's lexer, so the comment ends at the close that matches its own opening, not at the first one.
     */
    public static int blockCommentEnd(final String sql, final int open) {
        int depth = 1;
        int i = open + 2;
        while (i + 1 < sql.length()) {
            if (sql.startsWith("*/", i)) {
                i += 2;
                if (--depth == 0) {
                    return i;
                }
            } else if (sql.startsWith("/*", i)) {
                i += 2;
                depth++;
            } else {
                i++;
            }
        }
        return -1;
    }

    /** The statements of {@code sql}, stripped, in order; empty for a blank or comment-only block. */
    public static List<String> split(final String sql) {
        final List<String> out = new ArrayList<>();
        if (sql == null) {
            return out;
        }
        final int n = sql.length();
        int start = 0;
        int i = 0;
        while (i < n) {
            final char c = sql.charAt(i);
            if (c == '\'' || c == '"') {
                final boolean escapes = c == '\'' && isEscapePrefix(sql, i);
                int j = i + 1;
                while (j < n) {
                    if (escapes && sql.charAt(j) == '\\') {
                        j += 2; // a backslash escape inside E'…'
                        continue;
                    }
                    if (sql.charAt(j) == c) {
                        if (j + 1 < n && sql.charAt(j + 1) == c) {
                            j += 2; // a doubled quote inside the literal
                            continue;
                        }
                        break;
                    }
                    j++;
                }
                i = Math.min(n, j + 1);
            } else if (c == '$') {
                final int tagEnd = dollarTagEnd(sql, i);
                if (tagEnd < 0) {
                    i++;
                } else {
                    final int close = sql.indexOf(sql.substring(i, tagEnd), tagEnd);
                    i = close < 0 ? n : close + tagEnd - i;
                }
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                final int eol = lineCommentEnd(sql, i);
                i = eol < 0 ? n : eol + 1;
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                final int end = blockCommentEnd(sql, i);
                i = end < 0 ? n : end;
            } else if (c == ';') {
                add(out, sql.substring(start, i));
                start = i + 1;
                i++;
            } else {
                i++;
            }
        }
        add(out, sql.substring(start));
        return out;
    }

    /** An {@code E} or {@code e} right before the quote at {@code quote} that starts a word: an escape string. */
    private static boolean isEscapePrefix(final String sql, final int quote) {
        if (quote < 1) {
            return false;
        }
        final char e = sql.charAt(quote - 1);
        return (e == 'E' || e == 'e') && (quote < 2 || !isIdentifierPart(sql.charAt(quote - 2)));
    }

    /**
     * The index after the opening dollar quote at {@code at} ({@code $$} or {@code $tag$}, the tag an identifier
     * that does not start with a digit), or -1: {@code $1} is a parameter and {@code a$b} an identifier.
     */
    private static int dollarTagEnd(final String sql, final int at) {
        if (at > 0 && isIdentifierPart(sql.charAt(at - 1))) {
            return -1;
        }
        int j = at + 1;
        if (j < sql.length() && (Character.isLetter(sql.charAt(j)) || sql.charAt(j) == '_')) {
            while (j < sql.length() && (Character.isLetterOrDigit(sql.charAt(j)) || sql.charAt(j) == '_')) {
                j++;
            }
        }
        return j < sql.length() && sql.charAt(j) == '$' ? j + 1 : -1;
    }

    private static boolean isIdentifierPart(final char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static void add(final List<String> out, final String statement) {
        if (!Classifier.isCommentOnly(statement)) {
            out.add(statement.strip());
        }
    }
}
