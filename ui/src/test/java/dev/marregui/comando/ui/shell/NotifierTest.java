package dev.marregui.comando.ui.shell;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/// [Notifier] runs the desktop notification command, bounded, and quotes its text for AppleScript.
/// - A notification that does not finish is stopped at its bound, with the processes it started.
/// - A notification that waits for input gets none and ends.
/// - The text is escaped for AppleScript and clipped to 200 characters.
class NotifierTest {

    /// `sleep 30` with a 200 ms bound returns false well within 5 s.
    @Test
    void aNotificationThatDoesNotFinishIsStoppedAtItsBound() {
        final boolean done = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> Notifier.run(List.of("sleep", "30"), Duration.ofMillis(200)));
        assertThat(done).isFalse();
    }

    /// A notification command stopped at its bound takes the processes it started with it: the `sleep` a shell left
    /// running is gone too, not only the shell.
    @Test
    void aNotificationStoppedAtItsBoundEndsWhatItStarted(@TempDir final Path dir) throws Exception {
        final Path pid = dir.resolve("pid");
        final boolean done = Notifier.run(List.of("sh", "-c", "sleep 30 & echo $! > " + pid + "; wait"),
                Duration.ofMillis(500));
        assertThat(done).isFalse();
        assertThat(pid).as("the shell started its child before the bound").exists();
        final ProcessHandle child = ProcessHandle.of(Long.parseLong(Files.readString(pid).strip())).orElse(null);
        if (child != null) {
            // a child killed a moment ago may still be reaped; its end is awaited, bounded
            assertThatCode(() -> child.onExit().get(5, TimeUnit.SECONDS)).as("the child ended")
                    .doesNotThrowAnyException();
        }
    }

    /// `cat` returns true within its bound because its standard input is closed.
    @Test
    void aNotificationThatWaitsForInputGetsNoneAndEnds() {
        final boolean done = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> Notifier.run(List.of("cat"), Duration.ofSeconds(4)));
        assertThat(done).as("stdin is closed, so cat ends").isTrue();
    }

    /// [Notifier#escape] backslash-escapes quotes and backslashes, turns a newline into a space, and clips 300
    /// characters to 200 ending in `…`.
    @Test
    void theNotificationTextIsClippedAndQuotedForAppleScript() {
        assertThat(Notifier.escape("say \"hi\"\\\nnow")).isEqualTo("say \\\"hi\\\"\\\\ now");
        assertThat(Notifier.escape("x".repeat(300))).hasSize(200).endsWith("…");
    }
}
