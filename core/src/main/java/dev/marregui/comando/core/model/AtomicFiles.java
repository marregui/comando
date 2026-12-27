package dev.marregui.comando.core.model;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.function.Consumer;

import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.loop.DiskThread;

/**
 * Files written whole or not at all: the bytes go to a temporary file of a unique name in the target's folder, which
 * is then moved over the target, atomically where the file system can, else by a plain replacing move. A reader sees
 * the old content or the new, never half of it, and two writers of one file never share a temporary file. On any
 * failure the temporary file is deleted, the target is left as it was, and the exception reaches the caller. A
 * replaced target keeps its permissions, and a target that is a link stays one: the file it leads to is replaced.
 * <p>
 * The bytes are forced to the disk before the move, so a power cut cannot leave an empty file under the target's name.
 * Both run on the {@link DiskThread} while the caller waits, so any thread may write, the event thread included, and
 * the writes of one file reach it in the order they were made. When the call returns the file is in place, or the
 * caller has an {@link IOException} and the target stays as it was: the disk took longer than that thread's bound, or
 * too many writes were waiting. Once the move has begun the caller waits for the move's own result, however long that
 * takes. The event thread alone returns after a short bound, and the write completes behind it: until then a reader
 * sees the old content, and a failure goes to the log and to {@link DiskThread#onLateFailure}'s listener.
 */
public final class AtomicFiles {

    private AtomicFiles() {
    }

    /** Writes {@code bytes} to {@code target}, replacing it; the target's folder must exist. */
    public static void write(final Path target, final byte[] bytes) throws IOException {
        write(target, bytes, Files::move);
    }

    /** Writes {@code text} to {@code target} in UTF-8, replacing it; the target's folder must exist. */
    public static void writeString(final Path target, final String text) throws IOException {
        write(target, text.getBytes(StandardCharsets.UTF_8));
    }

    /** As {@link #write(Path, byte[])}, the temporary file moved into place by {@code mover}. */
    public static void write(final Path target, final byte[] bytes, final Mover mover) throws IOException {
        final Path file = linked(target);
        final Path dir = file.toAbsolutePath().getParent();
        final Path tmp = Files.createTempFile(dir, "." + file.getFileName() + ".", ".tmp");
        try {
            // before the bytes, so a target its owner made read-only refuses the write
            keepMode(file, tmp);
            Files.write(tmp, bytes);
        } catch (final IOException | RuntimeException | Error e) {
            // a failed delete must not hide why the write failed
            deleteAfter(e, tmp);
            throw e;
        }
        place(tmp, file, mover, failure -> deleteAfter(failure, tmp));
    }

    /** Deletes {@code tmp} after {@code failure}, a failure of the delete kept as suppressed by it. */
    public static void deleteAfter(final Throwable failure, final Path tmp) {
        try {
            Files.deleteIfExists(tmp);
        } catch (final IOException e) {
            failure.addSuppressed(e);
        }
    }

    /**
     * Moves {@code source} over {@code target}, atomically where the file system can, else by a plain replacing move;
     * for a file another program wrote in the target's folder. {@code source} stays where it was on failure, though it
     * may have the target's permissions by then. The event thread may return before the move, as for
     * {@link #write(Path, byte[])}.
     */
    public static void move(final Path source, final Path target) throws IOException {
        final Path file = linked(target);
        keepMode(file, source);
        place(source, file, Files::move, _ -> { }); // another program's file is not ours to delete
    }

    /** Has the disk take {@code written} and then moves it over {@code target}; {@code undo} runs if either fails. */
    private static void place(final Path written, final Path target, final Mover mover, final Consumer<Throwable> undo)
            throws IOException {
        DiskThread.shared().run("write " + target, () -> Mapped.force(written), () -> moveOver(written, target, mover),
                undo);
    }

    /** The file {@code target} leads to; {@code target} itself when it is no link, or one that leads nowhere. */
    private static Path linked(final Path target) throws IOException {
        return Files.isSymbolicLink(target) && Files.exists(target) ? target.toRealPath() : target;
    }

    /**
     * Gives {@code tmp} the permissions of the {@code target} it replaces: a temporary file is made readable by its
     * owner alone, and the move would carry that onto a file another program or person reads (a listing in the user's
     * folder). A new target keeps the temporary file's.
     */
    private static void keepMode(final Path target, final Path tmp) throws IOException {
        if (Files.exists(target) && Files.getFileStore(tmp).supportsFileAttributeView(PosixFileAttributeView.class)) {
            Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(target));
        }
    }

    private static void moveOver(final Path source, final Path target, final Mover mover) throws IOException {
        try {
            mover.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException _) {
            mover.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** How a file is moved into place: {@link Files#move}, or a stand-in in tests. */
    @FunctionalInterface
    public interface Mover {
        void move(Path from, Path to, CopyOption... options) throws IOException;
    }
}
