package dev.marregui.comando.claude;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;

/**
 * The lines of a child process's stdout, each ended by a newline or by the end of the output. A line over the limit is
 * skipped to its end, logged with its length, and the next one is read: one runaway line costs at most the limit in
 * memory and does not end the reading. For one thread.
 */
public final class ChildLines implements AutoCloseable {

    /**
     * A line's length at most, in chars. A choice: a message carries its images in base64, some MB each, so a few tens
     * of MB are still a message; this many times the sessions open is still within the heap.
     */
    public static final int MAX_CHARS = 64 * 1024 * 1024;
    private static final System.Logger LOG = System.getLogger(ChildLines.class.getName());
    private static final int BUFFER_CHARS = 1 << 16;
    /** A line's builder grown past this is not kept for the next line. */
    private static final int KEPT_CHARS = 1 << 20;

    private final String name;
    private final Reader in;
    private final int maxChars;
    private final char[] buffer = new char[BUFFER_CHARS];
    private int at;
    private int end;
    private StringBuilder line = new StringBuilder();

    /** Reads {@code out}, which {@link #close} closes; {@code name} says whose lines a skipped one was. */
    public ChildLines(final String name, final InputStream out) {
        this(name, out, MAX_CHARS);
    }

    ChildLines(final String name, final InputStream out, final int maxChars) {
        this.name = name;
        this.in = new InputStreamReader(out, StandardCharsets.UTF_8);
        this.maxChars = maxChars;
    }

    /** The next line that is not blank, without its newline; null at the end of the output. */
    public String next() throws IOException {
        long length = 0L;
        while (true) {
            if (at == end) {
                at = 0;
                end = Math.max(0, in.read(buffer));
                if (end == 0) {
                    return length > 0L ? taken(length) : null;
                }
            }
            int stop = at;
            while (stop < end && buffer[stop] != '\n') {
                stop++;
            }
            length += stop - at;
            if (length <= maxChars) {
                line.append(buffer, at, stop - at);
            } else if (!line.isEmpty()) {
                line = new StringBuilder();
            }
            at = stop;
            if (stop < end) {
                at++;
                final String taken = taken(length);
                if (taken != null) {
                    return taken;
                }
                length = 0L;
            }
        }
    }

    @Override
    public void close() throws IOException {
        in.close();
    }

    /** The line just read, {@code length} chars long, its builder emptied; null when it is blank or was too long. */
    private String taken(final long length) {
        if (length > maxChars) {
            LOG.log(System.Logger.Level.WARNING, "output line too long, skipped [child=" + name + ", chars=" + length
                    + ", limit=" + maxChars + ']');
            return null;
        }
        final int chars = !line.isEmpty() && line.charAt(line.length() - 1) == '\r' ? line.length() - 1 : line.length();
        final String text = line.substring(0, chars);
        if (line.capacity() > KEPT_CHARS) {
            line = new StringBuilder();
        } else {
            line.setLength(0);
        }
        return text.isBlank() ? null : text;
    }
}
