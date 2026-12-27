package dev.marregui.comando.ui.widgets.terminal;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.jediterm.core.util.TermSize;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// [Pty] runs a process on a pseudo-terminal.
/// - the process runs in the given directory on a tty with `TERM=xterm-256color` and sees resizes
/// - reading output records when the shell last wrote
/// - the login shell is an executable run with `-l`
class PtyTest {

    private static final long WAIT_SECONDS = 20;

    /// The child prints the real path of its directory, finds stdout a tty, sees `xterm-256color`, and reports the
    /// resized 50 rows by 132 columns. It asks for the size once it has read a line, sent after the resize.
    @Test
    void runsInTheDirectoryOnATerminalAndResizes(@TempDir final Path dir) throws Exception {
        final Pty pty = Pty.start(List.of("/bin/sh", "-c", "pwd; [ -t 1 ] && echo tty; echo $TERM; read go; stty size"),
                dir, 100, 40);
        try {
            pty.resize(new TermSize(132, 50));
            pty.write("\n");
            final String text = CompletableFuture.supplyAsync(() -> output(pty)).get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(text).contains(dir.toRealPath().toString()).contains("tty").contains("xterm-256color")
                    .contains("50 132");
            assertThat(pty.process().waitFor(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        } finally {
            pty.process().destroy(); // also ends a read that outlasted its wait
        }
    }

    /// Before any read the last output time is [InputGate#NO_OUTPUT]; a read that returns bytes sets it to no earlier
    /// than the read began.
    @Test
    void readingOutputRecordsWhenTheShellLastWrote(@TempDir final Path dir) throws Exception {
        final Pty pty = Pty.start(List.of("/bin/sh", "-c", "echo ready; read go"), dir, 80, 24);
        try {
            assertThat(pty.lastOutputNanos()).isEqualTo(InputGate.NO_OUTPUT);
            final long beforeNanos = System.nanoTime();
            final int n = CompletableFuture.supplyAsync(() -> read(pty, new char[256]))
                    .get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(n).isPositive();
            assertThat(pty.lastOutputNanos() - beforeNanos).isNotNegative();
        } finally {
            pty.process().destroy();
        }
    }

    /// [Pty#loginShell] is an executable path followed by `-l`.
    @Test
    void loginShellIsExecutable() {
        assertThat(Pty.loginShell()).hasSize(2).last().isEqualTo("-l");
        assertThat(Path.of(Pty.loginShell().getFirst())).isExecutable();
    }

    /** What the process prints until it ends or reports the resized terminal. */
    private static String output(final Pty pty) {
        final StringBuilder out = new StringBuilder();
        final char[] buf = new char[1024];
        for (int n; !out.toString().contains("50 132") && (n = read(pty, buf)) >= 0; ) {
            out.append(buf, 0, n);
        }
        return out.toString();
    }

    /** One read of the output; -1 once the process has ended, which closes the pty. */
    private static int read(final Pty pty, final char[] buf) {
        try {
            return pty.read(buf, 0, buf.length);
        } catch (final IOException _) {
            return -1;
        }
    }
}
