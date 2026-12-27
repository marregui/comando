package dev.marregui.comando.core.model;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;

import dev.marregui.comando.core.files.Mapped;

/**
 * Files written whole or not at all: the bytes go to a temporary file of a unique name in the target's folder, which
 * is then moved over the target, atomically where the file system can, else by a plain replacing move. A reader sees
 * the old content or the new, never half of it, and two writers of one file never share a temporary file. On any
 * failure the temporary file is deleted, the target is left as it was, and the exception reaches the caller. A
 * replaced target keeps its permissions, and a target that is a link stays one: the file it leads to is replaced.
 * <p>
 * The bytes are forced to the disk before the move, so a power cut after it cannot leave an empty file under the
 * target's name; {@link #writeStringUnforced} alone leaves that out.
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

    /**
     * As {@link #writeString}, the bytes not forced to the disk: for a file that means nothing once the machine has
     * gone down, which a power cut may leave empty. A force holds a virtual thread's carrier, and the scheduler may
     * start another in its place, so threads that write at once must not each force a file nobody needs by then.
     */
    public static void writeStringUnforced(final Path target, final String text) throws IOException {
        write(target, text.getBytes(StandardCharsets.UTF_8), Files::move, false);
    }

    /** As {@link #write(Path, byte[])}, the temporary file moved into place by {@code mover}. */
    public static void write(final Path target, final byte[] bytes, final Mover mover) throws IOException {
        write(target, bytes, mover, true);
    }

    /** Deletes {@code tmp} after {@code failure}, a failure of the delete kept as suppressed by it. */
    public static void deleteAfter(final Exception failure, final Path tmp) {
        try {
            Files.deleteIfExists(tmp);
        } catch (final IOException e) {
            failure.addSuppressed(e);
        }
    }

    /**
     * Moves {@code source} over {@code target}, atomically where the file system can, else by a plain replacing move;
     * for a file another program wrote in the target's folder. {@code source} stays where it was on failure, though it
     * may have the target's permissions by then.
     */
    public static void move(final Path source, final Path target) throws IOException {
        final Path file = linked(target);
        keepMode(file, source);
        Mapped.force(source);
        moveOver(source, file, Files::move);
    }

    private static void write(final Path target, final byte[] bytes, final Mover mover, final boolean forced)
            throws IOException {
        final Path file = linked(target);
        final Path dir = file.toAbsolutePath().getParent();
        final Path tmp = Files.createTempFile(dir, "." + file.getFileName() + ".", ".tmp");
        try {
            // before the bytes, so a target its owner made read-only refuses the write
            keepMode(file, tmp);
            Files.write(tmp, bytes);
            if (forced) {
                Mapped.force(tmp);
            }
            moveOver(tmp, file, mover);
        } catch (final IOException | RuntimeException e) {
            // only a failure leaves the temporary file (a moved one is gone, and deleting it would throw and catch
            // inside the JDK); a failed delete must not hide why the write failed
            deleteAfter(e, tmp);
            throw e;
        }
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
