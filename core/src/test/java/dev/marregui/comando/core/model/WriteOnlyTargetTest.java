package dev.marregui.comando.core.model;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// A target its owner may write but not read still gets its new content.
class WriteOnlyTargetTest {

    /// The target's mode is `-w-------`: the write is accepted, as the owner may write it.
    @Test
    void aWriteOnlyTargetIsWritten(@TempDir final Path dir) throws IOException {
        final Path file = Files.writeString(dir.resolve("settings.json"), "old");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("-w-------"));
        IOException refused = null;
        try {
            AtomicFiles.write(file, "new".getBytes(StandardCharsets.UTF_8));
        } catch (final IOException e) {
            refused = e;
        }
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        assertThat(refused).as("the save's failure").isNull();
        assertThat(file).hasContent("new");
    }
}
