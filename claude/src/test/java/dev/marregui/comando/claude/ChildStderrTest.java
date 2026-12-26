package dev.marregui.comando.claude;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// [ChildStderr] keeps the end of what a child wrote to its stderr, for the notice of its exit.
class ChildStderrTest {

    @TempDir
    private Path tmp;

    /// The last 40 lines are kept, in order, and the file is deleted; one that is gone gives nothing.
    @Test
    void theLastLinesAreTakenAndTheFileDeleted() throws IOException {
        final Path file = tmp.resolve("err");
        Files.writeString(file, IntStream.rangeClosed(1, 50).mapToObj(i -> "line " + i + '\n')
                .collect(Collectors.joining()));
        assertThat(ChildStderr.take(file).lines()).hasSize(40).startsWith("line 11").endsWith("line 50");
        assertThat(file).doesNotExist();
        assertThat(ChildStderr.take(file)).isEmpty();
    }

    /// The last line says why the child failed: blank lines after it are passed over; no text gives an empty one.
    @Test
    void theLastLineIsTheLastWithText() {
        assertThat(ChildStderr.lastLine("first\nout of memory\n\n  \n")).isEqualTo("out of memory");
        assertThat(ChildStderr.lastLine("only")).isEqualTo("only");
        assertThat(ChildStderr.lastLine("\n")).isEmpty();
        assertThat(ChildStderr.lastLine("")).isEmpty();
    }
}
