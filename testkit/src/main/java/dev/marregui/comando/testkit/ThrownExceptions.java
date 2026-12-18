package dev.marregui.comando.testkit;

import java.nio.file.Path;
import java.util.concurrent.Callable;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;

/**
 * Counts the exceptions code throws, caught or not, from a JFR recording of {@code jdk.JavaExceptionThrow}: shows that
 * a common path does not use an exception for control flow.
 */
public final class ThrownExceptions {

    private ThrownExceptions() {
    }

    /**
     * How many {@code type} exceptions, exactly that class, the calling thread threw while {@code action} ran; the
     * recording is written to {@code dump}.
     */
    public static long count(final Class<? extends Throwable> type, final Path dump, final Callable<?> action)
            throws Exception {
        try (final Recording recording = new Recording()) {
            recording.enable("jdk.JavaExceptionThrow");
            recording.start();
            action.call();
            recording.stop();
            recording.dump(dump);
        }
        final long thread = Thread.currentThread().threadId();
        return RecordingFile.readAllEvents(dump).stream()
                .filter(e -> e.getThread() != null && e.getThread().getJavaThreadId() == thread)
                .filter(e -> e.getClass("thrownClass").getName().equals(type.getName()))
                .count();
    }
}
