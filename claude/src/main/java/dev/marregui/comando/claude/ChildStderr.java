package dev.marregui.comando.claude;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import dev.marregui.comando.core.files.Mapped;

/** The file a child process's stderr goes to: its last lines say why the child failed, and it is deleted once read. */
public final class ChildStderr {

    private static final System.Logger LOG = System.getLogger(ChildStderr.class.getName());
    /** The lines kept, a choice: a stack trace's cause and its first frames, in a notice. */
    private static final int MAX_LINES = 40;
    /** Read from the file's end to find them: {@link #MAX_LINES} lines of over 1,600 bytes each. */
    private static final int TAIL_BYTES = 64 * 1024;

    private ChildStderr() {
    }

    /** The last lines of {@code file}, which is then deleted; empty when it cannot be read. */
    public static String take(final Path file) {
        String tail = "";
        try {
            tail = Mapped.read(file, f -> {
                final long from = Math.max(0L, f.size() - TAIL_BYTES);
                List<String> lines = f.text(from, f.size()).lines().toList();
                if (from > 0L && !lines.isEmpty()) {
                    lines = lines.subList(1, lines.size()); // a tail cut mid-file starts with a partial line
                }
                return String.join("\n", lines.subList(Math.max(0, lines.size() - MAX_LINES), lines.size()));
            });
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "cannot read stderr [file=" + file + ']', e);
        }
        drop(file);
        return tail;
    }

    /** The last line of {@code text} that is not blank; empty when there is none. */
    public static String lastLine(final String text) {
        final List<String> lines = text.strip().lines().toList();
        return lines.isEmpty() ? "" : lines.getLast();
    }

    /** Deletes {@code file} unread. */
    public static void drop(final Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "cannot delete [file=" + file + ']', e);
        }
    }
}
