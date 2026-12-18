package dev.marregui.comando.core.view;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.model.KitRoot;

import static org.assertj.core.api.Assertions.assertThat;

/// [DayIndex] regenerates the kit's newest scratchpad day folder's `INDEX.md` before it opens, and only that file.
///
/// - `<kit>/BRAIN/SCRATCHPAD/<YYYY-MM-DD>/INDEX.md` of the newest day folder is the day index, also named through a
///   link to the scratchpad; an older day folder's `INDEX.md`, an `INDEX.md` elsewhere, another file of the day
///   folder, and any file without a kit are not, and open as they are without the tool.
/// - Opening the day index runs the kit's tool's `snapshot` first, with `CLAUDE_CONFIG_DIR` naming the kit, and shows
///   what it wrote.
/// - A tool that fails, runs past its time or is missing leaves the file to open as it is, and the caller is told why
///   in one line.
class DayIndexTest {

    /// A whole second: the timeout the slow tool overruns, short enough for a unit test.
    private static final Duration SHORT = Duration.ofSeconds(1);

    private final List<String> told = new ArrayList<>();
    @TempDir
    private Path dir;
    private Path kit;
    private Path scratchpad;
    private Path index;
    private Path older;

    @BeforeEach
    void dayFolders() throws IOException {
        kit = Files.createDirectories(dir.resolve("kit"));
        scratchpad = Files.createDirectories(kit.resolve("BRAIN").resolve("SCRATCHPAD"));
        older = Files.writeString(Files.createDirectories(scratchpad.resolve("2026-12-10")).resolve("INDEX.md"), "old");
        index = Files.writeString(Files.createDirectories(scratchpad.resolve("2026-12-11")).resolve("INDEX.md"), "old");
    }

    /// The newest day folder's `INDEX.md` is the day index, also named through `..` and through a link to the
    /// scratchpad; the day before's `INDEX.md`, an `INDEX.md` in a folder that is no day, one in a day folder outside
    /// the scratchpad, the day folder's other files and any file without a kit are not.
    @Test
    void onlyTheNewestDayFoldersIndexRegenerates() throws IOException {
        final DayIndex day = new DayIndex(kit, kit.resolve("BRAIN"), SHORT);
        assertThat(day.regenerates(index)).isTrue();
        assertThat(day.regenerates(scratchpad.resolve("2026-12-11/work/../INDEX.md"))).isTrue();
        final Path link = Files.createSymbolicLink(dir.resolve("pad"), scratchpad);
        assertThat(day.regenerates(link.resolve("2026-12-11/INDEX.md"))).isTrue();

        assertThat(day.regenerates(older)).isFalse();
        assertThat(day.regenerates(link.resolve("2026-12-10/INDEX.md"))).isFalse();
        assertThat(day.regenerates(scratchpad.resolve("topic/INDEX.md"))).isFalse();
        assertThat(day.regenerates(scratchpad.resolve("2026-12-11/topic/INDEX.md"))).isFalse();
        assertThat(day.regenerates(dir.resolve("other/2026-12-11/INDEX.md"))).isFalse();
        assertThat(day.regenerates(scratchpad.resolve("2026-12-11/README.md"))).isFalse();
        assertThat(day.regenerates(scratchpad.resolve("2026-12-11/index.md"))).isFalse();
        assertThat(DayIndex.NONE.regenerates(index)).isFalse();
    }

    /// With no day folder left (the undated layout), the scratchpad's own `INDEX.md` is the index, also through a link;
    /// a topic's `INDEX.md` is not.
    @Test
    void withoutDayFoldersTheScratchpadsIndexRegenerates() throws IOException {
        Files.delete(older);
        Files.delete(older.getParent());
        Files.delete(index);
        Files.delete(index.getParent());
        final Path top = Files.writeString(scratchpad.resolve("INDEX.md"), "old");
        final DayIndex day = new DayIndex(kit, kit.resolve("BRAIN"), SHORT);
        assertThat(day.written()).isEqualTo(top);
        assertThat(day.regenerates(top)).isTrue();
        final Path link = Files.createSymbolicLink(dir.resolve("pad"), scratchpad);
        assertThat(day.regenerates(link.resolve("INDEX.md"))).isTrue();
        assertThat(day.regenerates(scratchpad.resolve("topic/INDEX.md"))).isFalse();
    }

    /// A root with a kit names its folder; one without a kit is [DayIndex#NONE].
    @Test
    void aRootWithoutAKitHasNoDayIndex() {
        final KitRoot.Manifest manifest = new KitRoot.Manifest("kit", "", List.of(), List.of(), List.of(), List.of());
        assertThat(DayIndex.of(new KitRoot(kit, Optional.of(manifest), dir)).kit()).isEqualTo(kit);
        assertThat(DayIndex.of(new KitRoot(kit, Optional.empty(), dir))).isEqualTo(DayIndex.NONE);
    }

    /// A brain outside the kit, named by `COMANDO_BRAIN`, holds the index: its scratchpad's `INDEX.md` regenerates,
    /// the kit's own `BRAIN` does not, and the tool is told the brain in `COMANDO_BRAIN`.
    @Test
    void aBrainOutsideTheKitHoldsTheIndex() throws IOException {
        final Path brain = Files.createDirectories(dir.resolve("elsewhere").resolve("brain"));
        final Path pad = Files.createDirectories(brain.resolve("SCRATCHPAD"));
        final Path top = Files.writeString(pad.resolve("INDEX.md"), "old");
        final KitRoot.Manifest manifest = new KitRoot.Manifest("kit", "", List.of(), List.of(), List.of(), List.of());
        final DayIndex day = DayIndex.of(new KitRoot(kit, Optional.of(manifest), dir, "", brain.toString()));
        assertThat(day.brain()).isEqualTo(brain);
        assertThat(day.written()).isEqualTo(top);
        assertThat(day.regenerates(top)).isTrue();
        assertThat(day.regenerates(index)).isFalse();

        tool("[ \"$1\" = snapshot ] && printf 'fresh %s' \"$COMANDO_BRAIN\" > '" + top + "'");
        assertThat(opened(day, top)).isEqualTo("fresh " + brain);
        assertThat(told).isEmpty();
    }

    /// The tool runs `snapshot` with `CLAUDE_CONFIG_DIR` naming the kit, and the view shows what it wrote, with
    /// nothing told.
    @Test
    void aDayIndexOpensAsTheKitsToolWroteIt() throws IOException {
        tool("[ \"$1\" = snapshot ] && printf 'fresh %s' \"$CLAUDE_CONFIG_DIR\" > '" + index + "'");
        final DayIndex day = new DayIndex(kit, kit.resolve("BRAIN"), SHORT);

        assertThat(opened(day, index)).isEqualTo("fresh " + kit);
        assertThat(told).isEmpty();
    }

    /// The day before's index, and another file of the newest day folder, open as they are: the tool never runs and
    /// nothing is told.
    @Test
    void anotherFileOpensWithoutTheTool() throws IOException {
        final Path other = Files.writeString(scratchpad.resolve("2026-12-11/NOTES.md"), "notes");
        final Path ran = dir.resolve("ran");
        tool("touch '" + ran + "'");
        final DayIndex day = new DayIndex(kit, kit.resolve("BRAIN"), SHORT);

        assertThat(opened(day, other)).isEqualTo("notes");
        assertThat(opened(day, older)).isEqualTo("old");
        assertThat(ran).doesNotExist();
        assertThat(told).isEmpty();
    }

    /// A tool that exits with 3 leaves the file as it was, opened, and its first line of standard error is told.
    @Test
    void aFailedToolStillOpensTheFile() throws IOException {
        tool("echo 'cdb is locked' >&2; echo more >&2; exit 3");
        final DayIndex day = new DayIndex(kit, kit.resolve("BRAIN"), SHORT);

        assertThat(opened(day, index)).isEqualTo("old");
        assertThat(told).containsExactly("INDEX.md opened as it is: the view could not be regenerated: "
                + "task-index snapshot exited with 3: cdb is locked");
    }

    /// A tool still running at its timeout is ended, and the file opens as it is soon after, with the time told.
    @Test
    void aToolPastItsTimeStillOpensTheFile() throws IOException {
        tool("exec sleep 30");
        final DayIndex day = new DayIndex(kit, kit.resolve("BRAIN"), SHORT);

        final long start = System.nanoTime();
        assertThat(opened(day, index)).isEqualTo("old");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        assertThat(told).containsExactly(
                "INDEX.md opened as it is: the view could not be regenerated: task-index snapshot ran past 1 s");
    }

    /// Without the tool the file opens as it is, and where the tool was looked for is told.
    @Test
    void aMissingToolStillOpensTheFile() throws IOException {
        final DayIndex day = new DayIndex(kit, kit.resolve("BRAIN"), SHORT);

        assertThat(opened(day, index)).isEqualTo("old");
        final Path tool = kit.resolve("tools/task-index/task-index");
        assertThat(told).containsExactly(
                "INDEX.md opened as it is: the view could not be regenerated: no task-index at " + tool);
    }

    private void tool(final String body) throws IOException {
        final Path t = Files.createDirectories(kit.resolve("tools").resolve("task-index")).resolve("task-index");
        Files.writeString(t, "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rwx------"));
    }

    private String opened(final DayIndex day, final Path file) throws IOException {
        if (day.open(file, 0, told::add).spec() instanceof ViewSpec.Markdown(final String markdown, final String f)) {
            assertThat(f).isEqualTo(file.toString());
            return markdown;
        }
        throw new AssertionError("not a Markdown view [file=" + file + "]");
    }
}
