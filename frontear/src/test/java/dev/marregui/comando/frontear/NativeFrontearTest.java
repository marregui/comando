package dev.marregui.comando.frontear;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.json.Json;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeout;

/// A managed child has bounded input, and its owner reports an unsuccessful exit.
@EnabledOnOs({OS.LINUX, OS.MAC})
final class NativeFrontearTest {

    @TempDir
    Path root;

    /// A command that cannot fit the native reader is refused before writing to the pipe.
    @Test
    void refusesAnOversizedCommandBeforeWriting() throws Exception {
        try (final NativeFrontear node = start("while IFS= read -r line; do :; done")) {
            assertThatThrownBy(() -> node.request(Json.object().put("operation", "watch")
                    .put("file", "x".repeat(12_000))))
                    .isInstanceOf(IOException.class);
            assertThat(node.running()).isTrue();
        }
    }

    /// The child can stop reading and still cannot hold the request and its owner open indefinitely.
    @Test
    void timesOutAChildThatNeverAnswers() throws Exception {
        final NativeFrontear node = start("exec sleep 30");
        // The command uses a three-second deadline. Allow two seconds for the test runner.
        final Duration allowance = Duration.ofSeconds(5);
        try {
            assertTimeout(allowance, () -> assertThatThrownBy(() ->
                    node.request(Json.object().put("operation", "watch")))
                    .isInstanceOf(IOException.class));
            assertThat(node.running()).isFalse();
        } finally {
            assertTimeout(allowance, () -> assertThatThrownBy(node::close)
                    .isInstanceOf(IllegalStateException.class));
        }
    }

    /// A child that exits 9 after EOF has a failed stop even though the process terminated.
    @Test
    void reportsANonZeroExitAfterClosingInput() throws Exception {
        final NativeFrontear node = start("while IFS= read -r line; do :; done\nexit 9");
        assertThatThrownBy(node::close).isInstanceOf(IllegalStateException.class);
        node.close();
        assertThat(node.running()).isFalse();
    }

    private NativeFrontear start(final String script) throws IOException, InterruptedException {
        final Path fixture = root.resolve("child");
        Files.writeString(fixture, "#!/bin/sh\nprintf '%s\\n' '{\"ready\":true,\"port\":12345}'\n" + script + '\n');
        Files.setPosixFilePermissions(fixture, PosixFilePermissions.fromString("rwx------"));
        return NativeFrontear.start(fixture, "fixture", 0, root, root.resolve("fixture.pub"));
    }
}
