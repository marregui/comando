package dev.marregui.comando.ui.kit.vcs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// [OpenedFiles] remembers which files the user has opened, bounded, in a file under the data root.
/// - The files opened are kept normalised, once each, oldest first, written whole with no temporary file left, and
///   read back.
/// - Listeners hear only of a file not opened before, until stopped.
/// - Past the bound the oldest is dropped.
/// - A store that cannot be read starts empty; a later version is kept as it is, with what the user is told once.
class OpenedFilesTest {

    /// Adding a path, a path with `..` to another, and the first again writes two normalised lines with no temporary
    /// file left, and a fresh load contains both and nothing else.
    @Test
    void theFilesOpenedAreKeptAndReadBack(@TempDir final Path dir) throws Exception {
        final Path store = dir.resolve("home").resolve("opened-files");
        final OpenedFiles o = OpenedFiles.load(store);
        assertThat(o.contains(Path.of("/a/x.md"))).as("nothing opened yet").isFalse();
        o.add(Path.of("/a/x.md"));
        o.add(Path.of("/a/b/../y.md"));
        o.add(Path.of("/a/x.md"));
        o.written().get(10, TimeUnit.SECONDS);
        assertThat(Files.readAllLines(store)).as("its version, then normalized, once each, oldest first")
                .containsExactly("# comando opened-files, version 1", "/a/x.md", "/a/y.md");
        assertThat(store.resolveSibling("opened-files.tmp")).doesNotExist();

        final OpenedFiles again = OpenedFiles.load(store);
        assertThat(again.contains(Path.of("/a/x.md"))).isTrue();
        assertThat(again.contains(Path.of("/a/y.md"))).isTrue();
        assertThat(again.contains(Path.of("/a/z.md"))).isFalse();
    }

    /// A file written before versions, one path a line, reads as version 1; one of a later version is kept as it is and
    /// never written over (record 133).
    @Test
    void anOldFileReadsAndALaterOneIsKeptAsItIs(@TempDir final Path dir) throws Exception {
        final Path old = Files.writeString(dir.resolve("old"), "/a/x.md\n");
        assertThat(OpenedFiles.load(old).contains(Path.of("/a/x.md"))).isTrue();
        final String later = "# comando opened-files, version 2\n/a/x.md\n";
        final Path newer = Files.writeString(dir.resolve("newer"), later);
        final OpenedFiles o = OpenedFiles.load(newer);
        assertThat(OpenedFiles.load(old).refusal()).isEmpty();
        assertThat(o.refusal()).as("what the user is told once")
                .startsWith("newer is of version 2, written by a later comando")
                .contains("nothing is saved to it");
        o.add(Path.of("/a/y.md"));
        o.written().get(10, TimeUnit.SECONDS);
        assertThat(Files.readString(newer)).isEqualTo(later);
    }

    /// A repeated add is not heard, a stopped listener hears nothing more, and an in-memory store's write is already
    /// complete.
    @Test
    void listenersHearOnlyOfAFileNotOpenedBefore() {
        final OpenedFiles o = OpenedFiles.inMemory();
        final AtomicInteger heard = new AtomicInteger();
        final Runnable stop = o.listen(heard::incrementAndGet);
        o.add(Path.of("/a/x.md"));
        o.add(Path.of("/a/x.md"));
        assertThat(heard).hasValue(1);
        stop.run();
        o.add(Path.of("/a/y.md"));
        assertThat(heard).hasValue(1);
        assertThat(o.written()).as("in memory: nothing written").isCompleted();
    }

    /// After [OpenedFiles#MAX] + 1 adds, the first is gone and the second and last remain.
    @Test
    void pastTheBoundTheOldestIsDropped() {
        final OpenedFiles o = OpenedFiles.inMemory();
        for (int i = 0; i <= OpenedFiles.MAX; i++) {
            o.add(Path.of("/f/" + i));
        }
        assertThat(o.contains(Path.of("/f/0"))).isFalse();
        assertThat(o.contains(Path.of("/f/1"))).isTrue();
        assertThat(o.contains(Path.of("/f/" + OpenedFiles.MAX))).isTrue();
    }

    /// A store path that is a folder loads as empty instead of failing.
    @Test
    void aStoreThatCannotBeReadStartsEmpty(@TempDir final Path dir) throws Exception {
        final Path store = Files.createDirectory(dir.resolve("opened-files"));
        final OpenedFiles o = OpenedFiles.load(store);
        assertThat(o.contains(store)).isFalse();
    }
}
