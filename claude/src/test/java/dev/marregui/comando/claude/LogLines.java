package dev.marregui.comando.claude;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/// The messages one class logs, from [#of] to [#close].
public final class LogLines implements AutoCloseable {

    private final Logger logger;
    private final List<String> lines = new CopyOnWriteArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(final LogRecord record) {
            lines.add(record.getMessage());
        }

        @Override
        public void flush() {
            // nothing is held back
        }

        @Override
        public void close() {
            // nothing to release
        }
    };

    private LogLines(final Logger logger) {
        this.logger = logger;
    }

    public static LogLines of(final Class<?> logging) {
        final LogLines lines = new LogLines(Logger.getLogger(logging.getName()));
        lines.logger.addHandler(lines.handler);
        return lines;
    }

    public List<String> lines() {
        return List.copyOf(lines);
    }

    @Override
    public void close() {
        logger.removeHandler(handler);
    }
}
