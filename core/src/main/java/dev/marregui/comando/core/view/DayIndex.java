package dev.marregui.comando.core.view;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import dev.marregui.comando.core.loop.Processes;
import dev.marregui.comando.core.model.KitRoot;

/**
 * The scratchpad's day index, {@code <kit>/BRAIN/SCRATCHPAD/<YYYY-MM-DD>/INDEX.md} of the newest day folder: a view of
 * the task index the kit keeps in cdb, generated when it is opened. Opening it first runs the kit's
 * {@code task-index snapshot}, with {@code CLAUDE_CONFIG_DIR} naming the kit, which rewrites that one file whole, then
 * shows the file; when the tool is missing, fails or runs past its time, the file opens as it is and the caller is told
 * why in one line. The index of an older day folder, which the tool does not write, opens as it is, with nothing told.
 *
 * @param kit     the kit's folder, absolute and normalised; empty without a kit, when no file is a day index
 * @param timeout how long the tool may run
 */
public record DayIndex(Path kit, Duration timeout) {

    /** The longest a regeneration holds the opening of the file back (Miguel, 2026-12-11). */
    public static final Duration TIMEOUT = Duration.ofSeconds(10);
    /** The file every day folder's index is. */
    public static final String NAME = "INDEX.md";
    /** No kit: no file is a day index. */
    public static final DayIndex NONE = new DayIndex(Path.of(""), TIMEOUT);
    /** The variable that names the kit to the tool, as to every Claude Code it serves. */
    private static final String KIT_ENV = "CLAUDE_CONFIG_DIR";
    /** The most of the tool's output read back: its first line of standard error is all that is told. */
    private static final int MAX_OUT = 64 * 1024;
    private static final Pattern DAY = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    /** The day index of {@code root}'s kit; {@link #NONE} without a kit. */
    public static DayIndex of(final KitRoot root) {
        return root.kit().isPresent() ? new DayIndex(root.dir(), TIMEOUT) : NONE;
    }

    /** What the window tells when {@code file} opens as it is: the regeneration failed for {@code why}. */
    public static String notice(final Path file, final String why) {
        return file.getFileName() + " opened as it is: the view could not be regenerated: " + why;
    }

    /** The kit's {@code tools/task-index/task-index}. */
    public Path tool() {
        return kit.resolve("tools").resolve("task-index").resolve("task-index");
    }

    /** The folder of the day folders, where the tool writes: {@code BRAIN/SCRATCHPAD} under the kit. */
    public Path scratchpad() {
        return kit.resolve("BRAIN").resolve("SCRATCHPAD");
    }

    /**
     * Whether {@code file} is the index of the newest day folder, the one file the tool writes, so opening it
     * regenerates it first.
     */
    public boolean regenerates(final Path file) {
        if (kit.toString().isEmpty()) {
            return false;
        }
        final Path f = file.toAbsolutePath().normalize();
        final Path day = f.getParent();
        if (f.getFileName() == null || !f.getFileName().toString().equals(NAME) || day == null
                || day.getFileName() == null || !DAY.matcher(day.getFileName().toString()).matches()) {
            return false;
        }
        final Path folder = day.getParent();
        final Optional<String> newest = newestDay();
        if (folder == null || newest.isEmpty() || !newest.get().equals(day.getFileName().toString())) {
            return false;
        }
        final Path scratchpad = scratchpad();
        if (folder.equals(scratchpad)) {
            return true;
        }
        // the scratchpad named through a link is still the scratchpad
        try {
            return Files.isDirectory(folder) && Files.isDirectory(scratchpad)
                    && folder.toRealPath().equals(scratchpad.toRealPath());
        } catch (final IOException _) {
            return false;
        }
    }

    /**
     * Regenerates {@code file} when it is the newest day index; blocks up to {@link #timeout}, so never on the UI
     * thread.
     *
     * @return empty when the file was regenerated or is no day index the tool writes; else why it was not, one line
     */
    public String regenerate(final Path file) {
        if (!regenerates(file)) {
            return "";
        }
        final Path tool = tool();
        if (!Files.isExecutable(tool)) {
            return "no task-index at " + tool;
        }
        try {
            final Processes.Result r = Processes.run(List.of(tool.toString(), "snapshot"),
                    env -> env.put(KIT_ENV, kit.toString()), null, null, timeout, MAX_OUT);
            if (r.timedOut()) {
                return "task-index snapshot ran past " + timeout.toSeconds() + " s";
            }
            if (r.exitCode() != 0) {
                final String first = r.stderr().strip().lines().findFirst().orElse("");
                return "task-index snapshot exited with " + r.exitCode() + (first.isEmpty() ? "" : ": " + first);
            }
            return "";
        } catch (final IOException e) {
            return "task-index could not start: " + e.getMessage();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return "the regeneration was interrupted";
        }
    }

    /**
     * Opens {@code file} as a view at {@code line}, regenerated first when it is the newest day index; a regeneration
     * that failed is told to {@code notRegenerated}, and the file is read as it is.
     *
     * @throws IOException as {@link FileView#read}
     */
    public FileView open(final Path file, final int line, final Consumer<String> notRegenerated) throws IOException {
        final String why = regenerate(file);
        if (!why.isEmpty()) {
            notRegenerated.accept(notice(file, why));
        }
        return FileView.read(file, line);
    }

    /**
     * The newest day folder's name, the greatest {@code YYYY-MM-DD} folder of the scratchpad, as the tool picks the
     * file it writes; empty when there is none.
     */
    private Optional<String> newestDay() {
        try (Stream<Path> folders = Files.list(scratchpad())) {
            return folders.filter(Files::isDirectory).map(p -> p.getFileName().toString())
                    .filter(n -> DAY.matcher(n).matches()).max(String::compareTo);
        } catch (final IOException _) {
            return Optional.empty();
        }
    }
}
