package dev.marregui.comando.claude;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;

import dev.marregui.comando.core.loop.Queues;

/**
 * The lines waiting for a child process's stdin. {@link #send} never waits for the child: a child that stops reading
 * its input fills the pipe and holds only the one errand that runs {@link #writeAll}, which owns the stream. A write
 * held by a full pipe ends when the child does, not on an interrupt, so the child is killed before its errands close.
 */
public final class ChildStdin {

    private static final System.Logger LOG = System.getLogger(ChildStdin.class.getName());
    private static final String END = new String("end-of-input");
    /** Lines queued at most, a choice: a turn sends a handful, so a child this far behind has stopped reading. */
    private static final int MAX_LINES = 1_024;

    /** The queue's name, and its depth and peak, for the metrics log ({@link Queues}). */
    private final String name;
    private final Queues.Gauge queued;
    private final OutputStream out;
    /** Holds at most {@link #MAX_LINES} lines and the end; {@link #send} refuses a line past them. */
    private final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();
    /** No line is queued any more: the input was ended, or its writer has. Guarded by {@link #lines}. */
    private boolean ended;

    public ChildStdin(final String name, final OutputStream out) {
        this.name = name;
        this.queued = Queues.gauge(name);
        this.out = out;
    }

    /** Queues {@code line}; false, the line dropped, when the input has ended or the child has stopped reading. */
    public boolean send(final String line) {
        final boolean full;
        synchronized (lines) {
            full = !ended && lines.size() >= MAX_LINES;
            if (!ended && !full) {
                queued.added();
                lines.add(line);
                return true;
            }
        }
        if (full) {
            LOG.log(System.Logger.Level.WARNING, "child does not read its stdin, line dropped [queue=" + name
                    + ", limit=" + MAX_LINES + ']');
        } else {
            LOG.log(System.Logger.Level.DEBUG, "stdin closed, line dropped [queue=" + name + ']');
        }
        return false;
    }

    /** Closes the child's stdin once the lines queued before are written; returns at once. */
    public void end() {
        synchronized (lines) {
            if (!ended) {
                ended = true;
                queued.added();
                lines.add(END);
            }
        }
    }

    /**
     * Writes the queued lines until the input ends, then closes the stream; run by one errand. False when the pipe
     * failed or the errand was interrupted first, so lines already accepted may not have reached the child.
     */
    public boolean writeAll() {
        try (final BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8))) {
            while (true) {
                final String line = lines.take();
                queued.removed();
                if (line == END) {
                    return true;
                }
                writer.write(line);
                writer.write('\n');
                writer.flush();
            }
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "stdin closed [queue=" + name + ", cause=" + e.getMessage() + ']');
            return false;
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            abandon();
        }
    }

    /** Refuses every line from now on and drops the gauge: nothing writes the queue, or its writer never started. */
    public void abandon() {
        synchronized (lines) {
            ended = true;
            lines.clear();
        }
        Queues.drop(name, queued);
    }
}
