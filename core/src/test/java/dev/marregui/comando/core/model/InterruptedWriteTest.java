package dev.marregui.comando.core.model;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// A save on a thread whose owner has asked it to stop: the file still gets its new content.
class InterruptedWriteTest {

    /// The interrupt is pending when the write starts, as after an executor's `shutdownNow`: the new content is saved
    /// and the interrupt is still there for the thread's own loop to see.
    @Test
    void aPendingInterruptDoesNotLoseTheSave(@TempDir final Path dir) throws IOException {
        final Path file = Files.writeString(dir.resolve("settings.json"), "old");
        IOException refused = null;
        final boolean kept;
        Thread.currentThread().interrupt();
        try {
            AtomicFiles.write(file, "new".getBytes(StandardCharsets.UTF_8));
        } catch (final IOException e) {
            refused = e;
        } finally {
            kept = Thread.interrupted();
        }
        assertThat(refused).as("the save's failure").isNull();
        assertThat(file).hasContent("new");
        assertThat(kept).as("the interrupt is still pending").isTrue();
    }
}
