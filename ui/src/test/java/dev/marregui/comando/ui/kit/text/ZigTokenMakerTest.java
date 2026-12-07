package dev.marregui.comando.ui.kit.text;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.swing.SwingUtilities;
import javax.swing.text.Segment;

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;
import org.fife.ui.rsyntaxtextarea.Token;
import org.fife.ui.rsyntaxtextarea.TokenTypes;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [ZigTokenMaker] colours Zig, and every editor and highlighter reaches it through [Editors].
/// - Keywords, primitive types (any-width integers included) and the four literals take the keyword colours.
/// - Builtins are annotations; `@"…"` identifiers are not.
/// - `///` and `//!` are doc comments, `//` and `////` plain ones; a multiline string line is a string to its end.
/// - Numbers: decimal, hexadecimal and float, and a range `0..n` keeps its dots apart from the number.
class ZigTokenMakerTest {

    /// Each word of a declaration line takes its type: `pub` and `fn` keywords, `u8` and `u28` types, `null` a
    /// literal, `@intCast` a builtin, `@"type"` an identifier.
    @Test
    void wordsTakeTheirTypes() {
        final List<String> got = tokens(
                "pub fn len(x: u28) ?u8 { return @intCast(x) orelse null; } const @\"type\" = 1;");
        assertThat(got).contains("RESERVED_WORD pub", "RESERVED_WORD fn", "DATA_TYPE u28", "DATA_TYPE u8",
                "RESERVED_WORD return", "ANNOTATION @intCast", "RESERVED_WORD orelse", "LITERAL_BOOLEAN null",
                "RESERVED_WORD const", "IDENTIFIER @\"type\"", "IDENTIFIER len", "IDENTIFIER x");
    }

    /// `u0`, `i65535`, `u123456` and `usize` are types, as the compiler's primitive lookup reads them; `ux` and
    /// `i` are names.
    @Test
    void integerTypesOfAnyWidthAreTypes() {
        assertThat(tokens("u0 i65535 u123456 usize")).containsOnly("DATA_TYPE u0", "WHITESPACE  ",
                "DATA_TYPE i65535", "DATA_TYPE u123456", "DATA_TYPE usize");
        assertThat(tokens("ux i")).containsOnly("IDENTIFIER ux", "WHITESPACE  ", "IDENTIFIER i");
    }

    /// A line ending in `@`, mid-edit or mid-stream, and an `@` before a space are operators, not builtins.
    @Test
    void aLoneAtIsAnOperator() {
        assertThat(tokens("const std = @")).endsWith("OPERATOR @");
        assertThat(tokens("@ x")).startsWith("OPERATOR @");
        assertThat(Highlighter.runs("const std = @", "zig")).isNotEmpty();
    }

    /// The four comment shapes and a multiline string line, each one token to the line's end.
    @Test
    void commentsAndMultilineStringsRunToTheLineEnd() {
        assertThat(tokens("/// returns x")).containsExactly("COMMENT_DOCUMENTATION /// returns x");
        assertThat(tokens("//! module")).containsExactly("COMMENT_DOCUMENTATION //! module");
        assertThat(tokens("x // why")).containsExactly("IDENTIFIER x", "WHITESPACE  ", "COMMENT_EOL // why");
        assertThat(tokens("//// banner")).containsExactly("COMMENT_EOL //// banner");
        assertThat(tokens("    \\\\ text \"q\"")).containsExactly("WHITESPACE     ",
                "LITERAL_STRING_DOUBLE_QUOTE \\\\ text \"q\"");
    }

    /// Strings and characters keep their escapes; an unterminated string ends at the line's end.
    @Test
    void stringsAndCharactersKeepTheirEscapes() {
        assertThat(tokens("\"a\\\"b\" 'x' '\\n'")).containsExactly("LITERAL_STRING_DOUBLE_QUOTE \"a\\\"b\"",
                "WHITESPACE  ", "LITERAL_CHAR 'x'", "WHITESPACE  ", "LITERAL_CHAR '\\n'");
        assertThat(tokens("\"open")).containsExactly("LITERAL_STRING_DOUBLE_QUOTE \"open");
    }

    /// `1_000`, `0xFF`, `0x1p-3`, `1.5e+3`, a hex float whose fraction starts with a letter, and the range `0..n`.
    @Test
    void numbersAndRanges() {
        assertThat(tokens("1_000 0xFF 0x1p-3 1.5e+3")).containsExactly("LITERAL_NUMBER_DECIMAL_INT 1_000",
                "WHITESPACE  ", "LITERAL_NUMBER_HEXADECIMAL 0xFF", "WHITESPACE  ", "LITERAL_NUMBER_FLOAT 0x1p-3",
                "WHITESPACE  ", "LITERAL_NUMBER_FLOAT 1.5e+3");
        assertThat(tokens("0x1.fffffep+127")).containsExactly("LITERAL_NUMBER_FLOAT 0x1.fffffep+127");
        assertThat(tokens("0..n")).containsExactly("LITERAL_NUMBER_DECIMAL_INT 0", "SEPARATOR .", "SEPARATOR .",
                "IDENTIFIER n");
    }

    /// A `.zig` or `.zon` file and a `zig` fence take the Zig style, and a viewer made for it tokenizes with
    /// [ZigTokenMaker] and paints indentation guides four columns apart.
    @Test
    void editorsReachTheZigStyle() throws Exception {
        assertThat(Editors.styleFor(Path.of("/s/bands.zig"))).isEqualTo(ZigTokenMaker.STYLE);
        assertThat(Editors.styleFor(Path.of("/s/build.zig.zon"))).isEqualTo(ZigTokenMaker.STYLE);
        assertThat(Editors.styleFor("zig")).isEqualTo(ZigTokenMaker.STYLE);
        assertThat(Highlighter.runs("const x = 1;", "zig")).isNotEmpty();
        SwingUtilities.invokeAndWait(() -> {
            final RSyntaxTextArea a = Editors.viewer("zig");
            a.setText("const x = 1;");
            final Token first = a.getTokenListForLine(0);
            assertThat(first.getType()).isEqualTo(TokenTypes.RESERVED_WORD);
            assertThat(a.getPaintTabLines()).isTrue();
            assertThat(a.getTabSize()).isEqualTo(4);
        });
    }

    /// The tokens of `line` as `TYPE text`, without the closing null token.
    private static List<String> tokens(final String line) {
        final char[] chars = line.toCharArray();
        final List<String> out = new ArrayList<>();
        for (Token t = new ZigTokenMaker().getTokenList(new Segment(chars, 0, chars.length), TokenTypes.NULL, 0);
                t != null && t.isPaintable(); t = t.getNextToken()) {
            out.add(name(t.getType()) + " " + t.getLexeme());
        }
        return out;
    }

    private static String name(final int type) {
        for (final Field f : TokenTypes.class.getFields()) {
            try {
                if (f.getType() == int.class && f.getInt(null) == type && !f.getName().startsWith("DEFAULT")) {
                    return f.getName();
                }
            } catch (final IllegalAccessException e) {
                throw new IllegalStateException("cannot read token type [field=" + f.getName() + ']', e);
            }
        }
        return Integer.toString(type);
    }
}
