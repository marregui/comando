package dev.marregui.comando.mcp;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.port.QueryPort;

import static org.assertj.core.api.Assertions.assertThat;

/// [CopyText] writes rows in PostgreSQL's COPY text form, so every value reads back unambiguously and the whole stays
/// within its limit.
class CopyTextTest {

    /// SQL NULL, the text `null`, an empty text and the four escaped characters are all told apart.
    @Test
    void everyValueReadsBackUnambiguously() {
        assertThat(CopyText.copyLine(Arrays.asList(null, "null", "", "a\tb\nc\rd\\N")))
                .isEqualTo("\\N\tnull\t\ta\\tb\\nc\\rd\\\\N");
    }

    /// A cut that would leave half an escape drops it; a whole escaped backslash stays, as does a line that fits.
    @Test
    void aCutNeverSplitsAnEscape() {
        assertThat(CopyText.copyClip("ab\\N", 4)).isEqualTo("ab\\N");
        assertThat(CopyText.copyClip("ab\\Ncd", 4)).isEqualTo("ab…");
        assertThat(CopyText.copyClip("a\\\\bcd", 4)).isEqualTo("a\\\\…");
    }

    /// A statement without rows answers how many it changed, or that it is done.
    @Test
    void aStatementWithoutRowsSaysWhatItChanged() {
        assertThat(CopyText.format(new QueryPort.Rows(List.of(), List.of(), 3, false))).isEqualTo("3 rows changed");
        assertThat(CopyText.format(new QueryPort.Rows(List.of(), List.of(), -1, false))).isEqualTo("done");
    }

    /// Rows come under their header with their count, and a result the query cut says that more exist.
    @Test
    void rowsAreCountedUnderTheirHeader() {
        assertThat(CopyText.format(rows(List.of(List.of("1", "x")), false))).isEqualTo("a\tb\n1\tx\n(1 row)");
        assertThat(CopyText.format(rows(List.of(List.of("1", "x"), List.of("2", "y")), true)))
                .isEqualTo("a\tb\n1\tx\n2\ty\n(2 rows, more rows exist; refine the query or raise max_rows)");
    }

    /// A row that does not fit is cut and the rows after it are left out, both said in the answer.
    @Test
    void rowsPastTheLimitAreCutAndSaidSo() {
        final List<String> wide = List.of("1", "x".repeat(McpTools.MAX_RESULT_CHARS));
        final String out = CopyText.format(rows(Collections.nCopies(3, wide), false));
        assertThat(out).startsWith("a\tb\n1\txxx").contains("…\n(1 row, the last cut at ")
                .endsWith("more rows exist; refine the query or raise max_rows)");
        assertThat(out.length()).isLessThan(McpTools.MAX_RESULT_CHARS + 200);
    }

    private static QueryPort.Rows rows(final List<List<String>> rows, final boolean truncated) {
        return new QueryPort.Rows(List.of("a", "b"), rows, -1, truncated);
    }
}
