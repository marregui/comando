package dev.marregui.comando.core.model;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.loop.DiskThread;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [AtomicFiles] writes a file whole or not at all, through a uniquely named temporary file in the target's folder.
/// - A write creates the target, and a second write replaces its content.
/// - The disk thread forces the bytes, never the writer's own thread.
/// - A write returns with its file in place, on a platform thread as on a virtual one.
/// - A disk that does not answer holds the event thread's writes no longer than their bound, and none of them is in
///   place before the disk has its bytes.
/// - Writers of one path at once, and interrupted ones, leave whole files.
/// - No temporary file is left after a write that succeeds.
/// - A write that fails leaves no temporary file, leaves the target as it was, and reaches the caller.
/// - A cleanup that fails after a failed write is kept as suppressed, never in place of the write's failure.
/// - Where the file system cannot move atomically, a plain replacing move writes the file.
/// - A file another program wrote is moved over the target.
/// - A replaced file keeps its permissions; the temporary file's owner-only mode never reaches it.
/// - A link stays a link: the file it leads to is replaced, unless it leads nowhere.
/// - A read-only target refuses the write.
class AtomicFilesTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    @TempDir
    Path dir;
    /// Apart from `dir`, whose names the tests list.
    @TempDir
    Path recordings;

    /// [AtomicFiles#writeString] creates a missing target with the UTF-8 bytes of the text, and a second call replaces
    /// the content rather than appending; non-ASCII text round-trips.
    @Test
    void theContentIsWrittenAndReplaced() throws IOException {
        final Path target = dir.resolve("settings.json");
        AtomicFiles.writeString(target, "first ✓");
        assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEqualTo("first ✓");
        AtomicFiles.write(target, "2".getBytes(StandardCharsets.UTF_8));
        assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEqualTo("2");
    }

    /// A write and a move made on a virtual thread each force the temporary file once, both on the platform thread
    /// `disk-force`: on the writer's own it would hold a carrier, and the scheduler would add another.
    @Test
    void theDiskThreadForcesWhatAVirtualThreadWrites() throws Exception {
        final Path target = dir.resolve("sessions.json");
        final Path drawn = Files.writeString(dir.resolve(".d.tmp.png"), "new");
        final List<Exception> failures = new CopyOnWriteArrayList<>();
        final List<RecordedEvent> forces = forcesOf(() -> {
            final Thread writer = Thread.ofVirtual().name("test-writer").start(() -> {
                try {
                    AtomicFiles.writeString(target, "{}");
                    AtomicFiles.move(drawn, dir.resolve("d.png"));
                } catch (final IOException e) {
                    failures.add(e);
                }
            });
            assertThat(writer.join(WAIT)).as("the writer ended").isTrue();
        });
        assertThat(failures).isEmpty();
        assertThat(forces).hasSize(2).allSatisfy(e -> assertThat(e.getThread().getJavaName()).isEqualTo("disk-force"));
        assertThat(forces.getFirst().getString("path")).contains(".sessions.json.");
        assertThat(forces.getLast().getString("path")).isEqualTo(drawn.toString());
    }

    /// A disk held for 300 ms holds a write on a platform thread that is not the event thread as long: it returns with
    /// the file in place, so whoever reads the file next, or relies on it, finds what was written.
    @Test
    void aPlatformThreadsWriteReturnsWithTheFileInPlace() throws Exception {
        final Path target = dir.resolve("settings.json");
        final CountDownLatch held = new CountDownLatch(1);
        final Thread holder = onDisk(() -> {
            held.countDown();
            try {
                Thread.sleep(300); // three times what the event thread waits
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(held.await(WAIT.toMillis(), TimeUnit.MILLISECONDS)).as("the disk is held").isTrue();
        AtomicFiles.writeString(target, "new");
        assertThat(target).as("as the write returns").hasContent("new");
        assertThat(names()).containsExactly("settings.json");
        assertThat(holder.join(WAIT)).isTrue();
    }

    /// While the disk answers nobody, a write on the event thread returns with the old content still in place; once the
    /// disk answers, the temporary file is forced and only then takes the target's place, so no reader and no power cut
    /// finds a file whose bytes the disk does not have.
    @Test
    void aHeldDiskDoesNotHoldTheEventThreadsWrite() throws Exception {
        final Path target = Files.writeString(dir.resolve("settings.json"), "old");
        final List<String> whileHeld = new ArrayList<>();
        final List<RecordedEvent> forces = forcesOf(() -> asTheEventThreadOnAHeldDisk(() -> {
            AtomicFiles.writeString(target, "new");
            whileHeld.add(Files.readString(target));
        }));
        assertThat(whileHeld).containsExactly("old");
        assertThat(target).hasContent("new");
        assertThat(names()).containsExactly("settings.json");
        assertThat(forces).singleElement()
                .satisfies(e -> assertThat(e.getString("path")).contains(".settings.json."));
    }

    /// Ten files written by one event while the disk answers nobody wait together, not each: less than the second
    /// that ten bounds of 100 ms take at least. Each file is in place once the disk answers.
    @Test
    void theWritesOfOneEventDoNotAddTheirWaitsUp() throws Exception {
        final List<String> files = List.of("a", "b", "c", "d", "e", "f", "g", "h", "i", "j");
        final List<Long> tookMillis = new ArrayList<>();
        asTheEventThreadOnAHeldDisk(() -> {
            final long startNanos = System.nanoTime();
            for (final String name : files) {
                AtomicFiles.writeString(dir.resolve(name), "text");
            }
            tookMillis.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        });
        assertThat(tookMillis).singleElement(InstanceOfAssertFactories.LONG).isLessThan(1_000L);
        assertThat(names()).containsExactlyElementsOf(files);
    }

    /// An [Error] while the file is moved, as a machine out of memory throws, reaches the caller and leaves the target
    /// as it was and no temporary file.
    @Test
    void anErrorLeavesNoTemporaryFile() throws IOException {
        final Path target = Files.writeString(dir.resolve("a.json"), "old");
        final OutOfMemoryError error = new OutOfMemoryError("test");
        assertThatThrownBy(() -> AtomicFiles.write(target, new byte[] {1}, (_, _, _) -> {
            throw error;
        })).isSameAs(error);
        assertThat(target).hasContent("old");
        assertThat(names()).containsExactly("a.json");
    }

    /// More virtual writers of one path than the disk thread has places all succeed, and the file is one of theirs,
    /// whole, with no temporary file left.
    @Test
    void manyWritersOfOnePathLeaveOneWholeFile() throws Exception {
        final Path target = dir.resolve("one");
        final List<Exception> failures = new CopyOnWriteArrayList<>();
        final List<Thread> writers = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            final String text = ("w" + i + ' ').repeat(2_000);
            writers.add(Thread.ofVirtual().name("test-writer-" + i).start(() -> {
                try {
                    AtomicFiles.writeString(target, text);
                } catch (final IOException e) {
                    failures.add(e);
                }
            }));
        }
        for (final Thread writer : writers) {
            assertThat(writer.join(WAIT)).as(writer.getName()).isTrue();
        }
        assertThat(failures).isEmpty();
        final String read = Files.readString(target);
        assertThat(read).isEqualTo(read.substring(0, read.indexOf(' ') + 1).repeat(2_000));
        assertThat(names()).containsExactly("one");
    }

    /// Writers interrupted before they write and again while they wait have their files written whole, and each finds
    /// its interrupt still pending.
    @Test
    void interruptedWritersWriteWholeFilesAndKeepTheirInterrupt() throws Exception {
        final List<String> kept = new CopyOnWriteArrayList<>();
        final List<Exception> failures = new CopyOnWriteArrayList<>();
        final List<Thread> writers = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            final String name = "f" + i;
            writers.add(Thread.ofVirtual().name("test-writer-" + i).start(() -> {
                Thread.currentThread().interrupt();
                try {
                    AtomicFiles.writeString(dir.resolve(name), name);
                } catch (final IOException e) {
                    failures.add(e);
                }
                if (Thread.interrupted()) {
                    kept.add(name);
                }
            }));
        }
        for (final Thread writer : writers) {
            writer.interrupt();
            assertThat(writer.join(WAIT)).as(writer.getName()).isTrue();
        }
        assertThat(failures).isEmpty();
        assertThat(kept).hasSize(40);
        assertThat(names()).hasSize(40);
        for (final String name : names()) {
            assertThat(dir.resolve(name)).hasContent(name);
        }
    }

    /// After two successful writes the folder holds only the target: the temporary file was moved, not copied.
    @Test
    void noTemporaryFileIsLeftAfterAWrite() throws IOException {
        final Path target = dir.resolve("opened-files");
        AtomicFiles.writeString(target, "a\n");
        AtomicFiles.writeString(target, "a\nb\n");
        assertThat(names()).containsExactly("opened-files");
    }

    /// A target that is a non-empty folder cannot be replaced: the exception reaches the caller, the folder and what it
    /// holds stay, and no temporary file is left beside it.
    @Test
    void aFailingWriteLeavesNoTemporaryFileAndTheTargetUnchanged() throws IOException {
        final Path target = Files.createDirectory(dir.resolve("taken"));
        Files.writeString(target.resolve("inside.txt"), "kept");
        assertThatThrownBy(() -> AtomicFiles.writeString(target, "new")).isInstanceOf(IOException.class);
        assertThat(Files.isDirectory(target)).isTrue();
        assertThat(Files.readString(target.resolve("inside.txt"))).isEqualTo("kept");
        assertThat(names()).containsExactly("taken");
    }

    /// A write whose move fails and whose cleanup fails too reaches the caller with the move's failure, the cleanup's
    /// kept as suppressed: the cleanup never hides why the write failed.
    @Test
    void aFailedCleanupDoesNotHideWhyTheWriteFailed() {
        final Path target = dir.resolve("panels.json");
        final AtomicFiles.Mover refusing = (from, _, _) -> {
            // the temporary file becomes a non-empty folder, which deleteIfExists cannot remove
            Files.delete(from);
            Files.createDirectory(from);
            Files.writeString(from.resolve("inside.txt"), "x");
            throw new IOException("move refused");
        };
        assertThatThrownBy(() -> AtomicFiles.write(target, new byte[] {1}, refusing))
                .hasMessage("move refused")
                .satisfies(e -> assertThat(e.getSuppressed()).singleElement()
                        .isInstanceOf(DirectoryNotEmptyException.class));
    }

    /// A mover that refuses `ATOMIC_MOVE` with [AtomicMoveNotSupportedException] is called again with
    /// `REPLACE_EXISTING` alone, the file is written, and no temporary file is left.
    @Test
    void withoutAtomicMovesAPlainReplacingMoveWritesTheFile() throws IOException {
        final Path target = dir.resolve("tutorial.md");
        final List<List<CopyOption>> moves = new ArrayList<>();
        AtomicFiles.write(target, "# t".getBytes(StandardCharsets.UTF_8), (from, to, options) -> {
            moves.add(List.of(options));
            if (List.of(options).contains(StandardCopyOption.ATOMIC_MOVE)) {
                throw new AtomicMoveNotSupportedException(from.toString(), to.toString(), "no atomic rename here");
            }
            Files.move(from, to, options);
        });
        assertThat(moves).containsExactly(List.of(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING),
                List.of(StandardCopyOption.REPLACE_EXISTING));
        assertThat(Files.readString(target)).isEqualTo("# t");
        assertThat(names()).containsExactly("tutorial.md");
    }

    /// [AtomicFiles#move] puts a file written elsewhere in the folder over an existing target, which takes its content.
    @Test
    void aFileAnotherProgramWroteIsMovedOverTheTarget() throws IOException {
        final Path target = Files.writeString(dir.resolve("d.png"), "old");
        final Path drawn = Files.writeString(dir.resolve(".d.tmp.png"), "new");
        AtomicFiles.move(drawn, target);
        assertThat(Files.readString(target)).isEqualTo("new");
        assertThat(names()).containsExactly("d.png");
    }

    /// A listing the user keeps readable by all (`rw-r--r--`) is still `rw-r--r--` after a rewrite, although the
    /// temporary file it came from was made `rw-------`.
    @Test
    void aReplacedFileKeepsItsPermissions() throws IOException {
        final Path target = Files.writeString(dir.resolve("INDEX.md"), "old");
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r--r--"));
        AtomicFiles.writeString(target, "new");
        assertThat(Files.readString(target)).isEqualTo("new");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(target))).isEqualTo("rw-r--r--");
    }

    /// A file moved over an `r--r--r--` target takes that mode before it is forced to the disk, and still arrives.
    @Test
    void aFileIsMovedOverAReadOnlyTarget() throws IOException {
        final Path target = Files.writeString(dir.resolve("a.md"), "old");
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("r--r--r--"));
        AtomicFiles.move(Files.writeString(dir.resolve("a.md.new"), "new"), target);
        assertThat(target).hasContent("new");
    }

    /// A file moved over an `rw-r--r--` target takes that mode, although it was `rw-------` itself.
    @Test
    void aFileMovedOverTheTargetTakesItsPermissions() throws IOException {
        final Path target = Files.writeString(dir.resolve("layout.json"), "old");
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r--r--"));
        final Path source = Files.writeString(dir.resolve(".layout.tmp"), "new");
        Files.setPosixFilePermissions(source, PosixFilePermissions.fromString("rw-------"));
        AtomicFiles.move(source, target);
        assertThat(Files.readString(target)).isEqualTo("new");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(target))).isEqualTo("rw-r--r--");
    }

    /// A write to a link and a move over one replace the file it leads to, in that file's own folder; the link stays a
    /// link, and no temporary file is left in either folder.
    @Test
    void aLinkStaysALinkAndTheFileItLeadsToIsReplaced() throws IOException {
        final Path elsewhere = Files.createDirectory(dir.resolve("dotfiles"));
        final Path real = Files.writeString(elsewhere.resolve("settings.json"), "old");
        final Path link = Files.createSymbolicLink(dir.resolve("settings.json"), real);
        AtomicFiles.writeString(link, "written");
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readString(real)).isEqualTo("written");

        AtomicFiles.move(Files.writeString(dir.resolve(".settings.tmp"), "moved"), link);
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readString(real)).isEqualTo("moved");
        assertThat(names()).containsExactly("dotfiles", "settings.json");
        try (final Stream<Path> files = Files.list(elsewhere)) {
            assertThat(files).containsExactly(real);
        }
    }

    /// A link that leads nowhere has no file to replace: the write puts a file in the link's place.
    @Test
    void aLinkThatLeadsNowhereIsReplaced() throws IOException {
        final Path link = Files.createSymbolicLink(dir.resolve("settings.json"), dir.resolve("gone.json"));
        AtomicFiles.writeString(link, "new");
        assertThat(Files.isSymbolicLink(link)).isFalse();
        assertThat(Files.readString(link)).isEqualTo("new");
        assertThat(names()).containsExactly("settings.json");
    }

    /// A target its owner made read-only refuses the write and keeps its content.
    @Test
    void aReadOnlyTargetRefusesTheWrite() throws IOException {
        final Path target = Files.writeString(dir.resolve("INDEX.md"), "old");
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("r--r--r--"));
        assertThatThrownBy(() -> AtomicFiles.writeString(target, "new")).isInstanceOf(IOException.class);
        assertThat(Files.readString(target)).isEqualTo("old");
        assertThat(names()).containsExactly("INDEX.md");
    }

    /// Runs `body` on this thread, taken for the event thread meanwhile, while the disk thread is held by a task of its
    /// own; returns once all that `body` handed to it ended.
    private static void asTheEventThreadOnAHeldDisk(final Body body) throws Exception {
        final Thread event = Thread.currentThread();
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = onDisk(() -> {
            held.countDown();
            try {
                release.await(WAIT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertThat(held.await(WAIT.toMillis(), TimeUnit.MILLISECONDS)).as("the disk is held").isTrue();
            DiskThread.shared().eventThreadIs(() -> Thread.currentThread() == event);
            body.run();
        } finally {
            DiskThread.shared().eventThreadIs(() -> false);
            release.countDown();
        }
        assertThat(holder.join(WAIT)).isTrue();
        assertThat(DiskThread.shared().drain(WAIT.toMillis())).as("what the body left has ended").isTrue();
    }

    /// A virtual thread that has the disk thread run `task`.
    private static Thread onDisk(final DiskThread.Task task) {
        return Thread.ofVirtual().name("test-disk").start(() -> {
            try {
                DiskThread.shared().run("test", task, () -> { }, _ -> { });
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /// The forces to the disk of files in this test's folder while `body` runs, in the order they began.
    private List<RecordedEvent> forcesOf(final Body body) throws Exception {
        final Path events = recordings.resolve("forces.jfr");
        try (final Recording recording = new Recording()) {
            recording.enable("jdk.FileForce").withoutThreshold();
            recording.start();
            body.run();
            recording.stop();
            recording.dump(events);
        }
        return RecordingFile.readAllEvents(events).stream()
                .filter(e -> Path.of(e.getString("path")).startsWith(dir))
                .sorted(Comparator.comparing(RecordedEvent::getStartTime)).toList();
    }

    private List<String> names() throws IOException {
        try (final Stream<Path> files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @FunctionalInterface
    private interface Body {
        void run() throws Exception;
    }
}
