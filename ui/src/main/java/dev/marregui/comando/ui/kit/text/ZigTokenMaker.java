package dev.marregui.comando.ui.kit.text;

import java.util.Set;
import javax.swing.text.Segment;

import org.fife.ui.rsyntaxtextarea.Token;
import org.fife.ui.rsyntaxtextarea.TokenMakerBase;
import org.fife.ui.rsyntaxtextarea.TokenTypes;

/**
 * Zig for the editors, which RSyntaxTextArea does not know: keywords, primitive types and the literals {@code true},
 * {@code false}, {@code null} and {@code undefined} in the keyword colour; builtins ({@code @import}) in the
 * annotation colour; comments muted, doc comments ({@code ///}, {@code //!}) in italic; strings, characters and
 * numbers in theirs. Zig has no block comment and its multiline strings mark every line ({@code \\}), so a line never
 * depends on the line above it.
 */
public final class ZigTokenMaker extends TokenMakerBase {

    /** The style key editors and highlighters ask for. */
    public static final String STYLE = "text/zig";

    // the language reference's keyword list, Zig 0.17.1
    private static final Set<String> KEYWORDS = Set.of("addrspace", "align", "allowzero", "and", "anyframe", "anytype",
            "asm", "break", "callconv", "catch", "comptime", "const", "continue", "defer", "else", "enum", "errdefer",
            "error", "export", "extern", "fn", "for", "if", "inline", "linksection", "noalias", "noinline", "nosuspend",
            "opaque", "or", "orelse", "packed", "pub", "resume", "return", "struct", "suspend", "switch", "test",
            "threadlocal", "try", "union", "unreachable", "var", "volatile", "while");
    // the primitive types besides the integers of any width (u7, i128), which isAnyWidthInteger matches by shape
    private static final Set<String> TYPES = Set.of("isize", "usize", "c_char", "c_short", "c_ushort", "c_int",
            "c_uint", "c_long", "c_ulong", "c_longlong", "c_ulonglong", "c_longdouble", "f16", "f32", "f64", "f80",
            "f128", "bool", "anyopaque", "void", "noreturn", "type", "anyerror", "comptime_int", "comptime_float");
    private static final Set<String> LITERALS = Set.of("true", "false", "null", "undefined");

    @Override
    public Token getTokenList(final Segment text, final int initialTokenType, final int startOffset) {
        resetTokenList();
        final char[] a = text.array;
        final int end = text.offset + text.count;
        int i = text.offset;
        while (i < end) {
            final int from = i;
            i = tokenEnd(a, i, end);
            addToken(a, from, i - 1, typeOf(a, from, i), startOffset + from - text.offset);
        }
        addNullToken();
        return firstToken;
    }

    @Override
    public String[] getLineCommentStartAndEnd(final int languageIndex) {
        return new String[]{"//", null};
    }

    @Override
    public boolean getCurlyBracesDenoteCodeBlocks(final int languageIndex) {
        return true;
    }

    @Override
    public boolean getMarkOccurrencesOfTokenType(final int type) {
        return type == TokenTypes.IDENTIFIER;
    }

    @Override
    public boolean getShouldIndentNextLineAfter(final Token token) {
        return token != null && (token.isSingleChar('{') || token.isSingleChar('('));
    }

    /** Where the token starting at {@code start} ends: a comment or a multiline string line runs to the line's end. */
    private static int tokenEnd(final char[] a, final int start, final int end) {
        final char c = a[start];
        if (Character.isWhitespace(c)) {
            int i = start + 1;
            while (i < end && Character.isWhitespace(a[i])) {
                i++;
            }
            return i;
        }
        if (startsWith(a, start, end, '/', '/') || startsWith(a, start, end, '\\', '\\')) {
            return end;
        }
        if (c == '"' || c == '\'') {
            return quotedEnd(a, start, end, c);
        }
        if (c == '@' && start + 1 < end && a[start + 1] == '"') {
            return quotedEnd(a, start + 1, end, '"');
        }
        if (c == '@' && start + 1 < end && isIdentifierStart(a[start + 1])) {
            return identifierEnd(a, start + 1, end);
        }
        if (Character.isDigit(c)) {
            return numberEnd(a, start, end);
        }
        if (isIdentifierStart(c)) {
            return identifierEnd(a, start, end);
        }
        return start + 1;
    }

    /** The token type of {@code a[from, to)}, a token {@link #tokenEnd} delimited. */
    private static int typeOf(final char[] a, final int from, final int to) {
        final char c = a[from];
        if (Character.isWhitespace(c)) {
            return TokenTypes.WHITESPACE;
        }
        if (startsWith(a, from, to, '/', '/')) {
            // `///` and `//!` document; `////` is an ordinary comment, as zig fmt and the language reference read it
            final boolean bang = to - from > 2 && a[from + 2] == '!';
            final boolean triple = to - from > 2 && a[from + 2] == '/' && (to - from == 3 || a[from + 3] != '/');
            return bang || triple ? TokenTypes.COMMENT_DOCUMENTATION : TokenTypes.COMMENT_EOL;
        }
        if (c == '\\' || c == '"') {
            return TokenTypes.LITERAL_STRING_DOUBLE_QUOTE;
        }
        if (c == '\'') {
            return TokenTypes.LITERAL_CHAR;
        }
        if (c == '@' && to - from > 1) {
            return a[from + 1] == '"' ? TokenTypes.IDENTIFIER : TokenTypes.ANNOTATION;
        }
        if (Character.isDigit(c)) {
            return numberType(a, from, to);
        }
        if (isIdentifierStart(c)) {
            return wordType(new String(a, from, to - from));
        }
        return "{}()[];,.:".indexOf(c) >= 0 ? TokenTypes.SEPARATOR : TokenTypes.OPERATOR;
    }

    private static int wordType(final String word) {
        if (KEYWORDS.contains(word)) {
            return TokenTypes.RESERVED_WORD;
        }
        if (TYPES.contains(word) || isAnyWidthInteger(word)) {
            return TokenTypes.DATA_TYPE;
        }
        return LITERALS.contains(word) ? TokenTypes.LITERAL_BOOLEAN : TokenTypes.IDENTIFIER;
    }

    /**
     * {@code u} or {@code i} and digits: an integer type of that width, as the compiler's primitive lookup reads the
     * name; a width over 65535 is the compiler's error to report, not a different colour.
     */
    private static boolean isAnyWidthInteger(final String word) {
        if (word.length() < 2 || word.charAt(0) != 'u' && word.charAt(0) != 'i') {
            return false;
        }
        for (int k = 1; k < word.length(); k++) {
            if (!Character.isDigit(word.charAt(k))) {
                return false;
            }
        }
        return true;
    }

    private static int numberType(final char[] a, final int from, final int to) {
        final boolean hex = to - from > 2 && a[from] == '0' && (a[from + 1] == 'x' || a[from + 1] == 'X');
        for (int k = from; k < to; k++) {
            final char c = a[k];
            if (c == '.' || c == 'p' || c == 'P' || !hex && (c == 'e' || c == 'E')) {
                return TokenTypes.LITERAL_NUMBER_FLOAT;
            }
        }
        return hex ? TokenTypes.LITERAL_NUMBER_HEXADECIMAL : TokenTypes.LITERAL_NUMBER_DECIMAL_INT;
    }

    /**
     * The end of a number: digits, letters and underscores; a fraction point only when a digit of the number's base
     * follows, so a range
     * ({@code 0..n}) and a field access stay apart; a sign right after an exponent.
     */
    private static int numberEnd(final char[] a, final int start, final int end) {
        final boolean hex = start + 1 < end && a[start] == '0' && (a[start + 1] == 'x' || a[start + 1] == 'X');
        int i = start;
        while (i < end) {
            final char c = a[i];
            if (Character.isLetterOrDigit(c) || c == '_') {
                i++;
            } else if (c == '.' && i + 1 < end && Character.digit(a[i + 1], hex ? 16 : 10) >= 0) {
                i++;
            } else if ((c == '+' || c == '-') && isExponent(a[i - 1], hex)) {
                i++;
            } else {
                break;
            }
        }
        return i;
    }

    private static boolean isExponent(final char c, final boolean hex) {
        return hex ? c == 'p' || c == 'P' : c == 'e' || c == 'E';
    }

    /** The end of a quoted literal opened at {@code start}: after its closing quote, or the line's end. */
    private static int quotedEnd(final char[] a, final int start, final int end, final char quote) {
        int i = start + 1;
        while (i < end) {
            if (a[i] == '\\') {
                i += 2;
            } else if (a[i++] == quote) {
                return i;
            }
        }
        return end;
    }

    private static int identifierEnd(final char[] a, final int start, final int end) {
        int i = start;
        while (i < end && (Character.isLetterOrDigit(a[i]) || a[i] == '_')) {
            i++;
        }
        return i;
    }

    private static boolean isIdentifierStart(final char c) {
        return Character.isLetter(c) || c == '_';
    }

    private static boolean startsWith(
            final char[] a,
            final int at,
            final int end,
            final char first,
            final char second) {
        return at + 1 < end && a[at] == first && a[at + 1] == second;
    }
}
