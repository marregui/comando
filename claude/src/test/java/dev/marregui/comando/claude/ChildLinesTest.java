package dev.marregui.comando.claude;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [ChildLines] reads a child's output line by line and never holds a line longer than its limit.
class ChildLinesTest {

    /// Lines end at a newline, with or without a carriage return, and at the end of the output; blank ones are left
    /// out.
    @Test
    void linesAreReadWithoutTheirEndsAndBlankOnesLeftOut() throws IOException {
        assertThat(read("a\r\n\n  \nb\u00e9\nlast", 10)).containsExactly("a", "b\u00e9", "last");
    }

    /// A line of the limit's length is read; one char more and it is skipped to its end, the next line read whole.
    @Test
    void aLineOverTheLimitIsSkippedAndTheNextOneRead() throws IOException {
        assertThat(read("12345\n123456\nnext\n", 5)).containsExactly("12345", "next");
    }

    /// A line many times the read buffer's size is skipped the same way, also as the last one without a newline.
    @Test
    void aLineOverManyBuffersIsSkipped() throws IOException {
        final String runaway = "x".repeat(300_000);
        assertThat(read("first\n" + runaway + "\nnext\n" + runaway, 100_000)).containsExactly("first", "next");
        assertThat(read("first\n" + runaway + "\nnext", 300_000)).containsExactly("first", runaway, "next");
    }

    private static List<String> read(final String output, final int maxChars) throws IOException {
        final List<String> lines = new ArrayList<>();
        try (final ChildLines in = new ChildLines("test",
                new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8)), maxChars)) {
            String line;
            while ((line = in.next()) != null) {
                lines.add(line);
            }
        }
        return lines;
    }
}
