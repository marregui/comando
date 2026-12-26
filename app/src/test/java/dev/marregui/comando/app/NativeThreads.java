package dev.marregui.comando.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The operating system's view of this process's threads, for a failure message: a thread that native code started and
 * attached to the JVM has no Java frame and a default name ({@code Thread-6}), so only its native side names the
 * library that made it. On macOS, every thread whose native name does not start with {@code Java: } (the name the JVM
 * gives the threads it starts) with the libraries on its stack, from one second of {@code sample}; on Linux, the native
 * names of the process's threads with their counts. Elsewhere, or when the view cannot be read, a line that says so.
 */
final class NativeThreads {

    private static final Pattern LIBRARY = Pattern.compile("\\(in ([^)]+)\\)");
    /**
     * The wait for one second of {@code sample}: a run took 1.5 to 1.9 s on a MacBook Pro (2026-12-17), and about
     * eight times that covers a loaded CI runner.
     */
    private static final long SAMPLE_WAIT_SECONDS = 15L;
    private static final Pattern THREAD = Pattern.compile("^\\s+\\d+ (Thread_\\d+.*)$");

    private NativeThreads() {
    }

    /** The view as text, one thread a line; never throws. */
    static String describe() {
        final String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (os.contains("mac")) {
                return "native threads not started by the JVM (sample):\n" + sampled();
            }
            if (os.contains("linux")) {
                return "native thread names (/proc/self/task):\n" + procNames();
            }
            return "no native view of the threads [os=" + os + "]\n";
        } catch (final IOException | RuntimeException e) {
            return "cannot read the native view of the threads [cause=" + e + "]\n";
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return "interrupted while reading the native view of the threads\n";
        }
    }

    /** Each thread of {@code sample}'s call graph whose name is not the JVM's, with the libraries on its stack. */
    static String notTheJvms(final List<String> lines) {
        final StringBuilder out = new StringBuilder();
        String thread = null;
        final TreeSet<String> libraries = new TreeSet<>();
        for (final String line : lines) {
            final Matcher header = THREAD.matcher(line);
            if (header.matches() || line.startsWith("Total number in stack")) {
                append(out, thread, libraries);
                thread = header.matches() ? header.group(1) : null;
                libraries.clear();
                if (thread == null) {
                    break;
                }
                continue;
            }
            if (thread != null) {
                final Matcher library = LIBRARY.matcher(line);
                while (library.find()) {
                    libraries.add(library.group(1));
                }
            }
        }
        append(out, thread, libraries);
        return out.toString();
    }

    /**
     * One second of {@code sample} on this process, its threads read by {@link #notTheJvms}; a run that fails says so
     * with its exit status and output, and a run left behind by a timeout or an interrupt is ended before its file is
     * deleted, so it cannot write it again.
     */
    private static String sampled() throws IOException, InterruptedException {
        final Path file = Files.createTempFile("native-threads", ".txt");
        final Path log = Files.createTempFile("native-threads", ".log");
        Process sample = null;
        try {
            sample = new ProcessBuilder("/usr/bin/sample", String.valueOf(ProcessHandle.current().pid()), "1", "-file",
                    file.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            if (!sample.waitFor(SAMPLE_WAIT_SECONDS, TimeUnit.SECONDS)) {
                return "sample did not end [seconds=" + SAMPLE_WAIT_SECONDS + "]\n";
            }
            if (sample.exitValue() != 0) {
                return "sample failed [exit=" + sample.exitValue() + ", output=" + Files.readString(log).strip()
                        + "]\n";
            }
            return notTheJvms(Files.readAllLines(file, StandardCharsets.UTF_8));
        } finally {
            if (sample != null && sample.isAlive()) {
                try {
                    sample.destroyForcibly().waitFor(SAMPLE_WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            Files.deleteIfExists(file);
            Files.deleteIfExists(log);
        }
    }

    private static void append(final StringBuilder out, final String thread, final TreeSet<String> libraries) {
        if (thread != null && !thread.contains("Java: ")) {
            out.append("    ").append(thread.strip()).append(" in ").append(libraries).append('\n');
        }
    }

    private static String procNames() throws IOException {
        final TreeMap<String, Integer> names = new TreeMap<>();
        final List<Path> tasks = new ArrayList<>();
        try (final Stream<Path> listed = Files.list(Path.of("/proc/self/task"))) {
            listed.forEach(tasks::add);
        }
        for (final Path task : tasks) {
            try {
                names.merge(Files.readString(task.resolve("comm")).strip(), 1, Integer::sum);
            } catch (final IOException _) {
                // the thread ended between the listing and the read
            }
        }
        final StringBuilder out = new StringBuilder();
        names.forEach((name, count) -> out.append("    ").append(name).append(" x").append(count).append('\n'));
        return out.toString();
    }
}
