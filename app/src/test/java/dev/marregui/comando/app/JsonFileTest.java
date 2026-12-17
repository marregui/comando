package dev.marregui.comando.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.json.bind.TypeRef;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// [JsonFile] writes a store file only when it would change: the same content again leaves the file as it is, unless
/// something outside changed or removed it since.
class JsonFileTest {

    @TempDir
    Path dir;

    /// A second write of the same list leaves the file in place (same file key); a different list replaces it.
    @Test
    void theSameContentAgainLeavesTheFileAsItIs() throws IOException {
        final JsonFile<List<String>> f = file();
        f.write(List.of("a", "b"));
        final Object first = key(f);
        f.write(List.of("a", "b"));
        assertThat(key(f)).as("not written again").isEqualTo(first);
        f.write(List.of("a", "b", "c"));
        assertThat(key(f)).as("other content is written").isNotEqualTo(first);
        assertThat(f.read()).containsExactly("a", "b", "c");
    }

    /// A file another program rewrote since the last write is written again, though the list is the same.
    @Test
    void aFileChangedOutsideIsWrittenAgainWithTheSameContent() throws IOException {
        final JsonFile<List<String>> f = file();
        f.write(List.of("a"));
        Files.writeString(f.path(), "{\"version\":1,\"names\":[\"outside\"]}");
        f.write(List.of("a"));
        assertThat(f.read()).containsExactly("a");
    }

    /// A file removed since the last write is written again, though the list is the same.
    @Test
    void aFileRemovedOutsideIsWrittenAgainWithTheSameContent() throws IOException {
        final JsonFile<List<String>> f = file();
        f.write(List.of("a"));
        Files.delete(f.path());
        f.write(List.of("a"));
        assertThat(f.read()).containsExactly("a");
    }

    /// A name holding a lone surrogate (an agent's panel title cut mid-emoji) reads back as written: the file keeps it
    /// as an escape, never as `?`.
    @Test
    void aLoneSurrogateReadsBackAsWritten() throws IOException {
        final JsonFile<List<String>> f = file();
        final String clipped = "clipped \uD83D";
        f.write(List.of(clipped));
        assertThat(f.read()).containsExactly(clipped);
        assertThat(Files.readString(f.path())).contains("\\uD83D");
    }

    /// A file that cannot be opened (no permission, as with too many open files) may hold a good list: it stays where
    /// it is, with its bytes, and the file says why it is refused.
    @Test
    void aFileThatCannotBeReadStaysInPlace() throws IOException {
        final JsonFile<List<String>> f = file();
        f.write(List.of("kept"));
        final byte[] before = Files.readAllBytes(f.path());
        unreadable(f.path(), () -> {
            assertThat(f.read()).isNull();
            assertThat(f.refused()).contains("names.json cannot be read");
        });
        assertThat(Files.readAllBytes(f.path())).isEqualTo(before);
        assertThat(asides()).as("nothing moved aside").isEmpty();
    }

    /// The save after a read that failed is refused: the file keeps the list it had, and is not replaced by the empty
    /// list the failed read left the store with.
    @Test
    void aFileThatCannotBeReadIsNotOverwrittenByTheNextSave() throws IOException {
        final JsonFile<List<String>> f = file();
        f.write(List.of("kept"));
        unreadable(f.path(), () -> assertThat(f.read()).isNull());
        assertThatThrownBy(() -> f.write(List.of())).isInstanceOf(IOException.class);
        assertThat(f.read()).containsExactly("kept");
    }

    /// A file whose content is not JSON is moved aside, so the next save starts a new one.
    @Test
    void aFileOfInvalidJsonIsMovedAside() throws IOException {
        final JsonFile<List<String>> f = file();
        Files.writeString(f.path(), "{\"version\":1,\"names\":[");
        assertThat(f.read()).isNull();
        assertThat(f.refused()).isEmpty();
        assertThat(f.exists()).isFalse();
        assertThat(asides()).hasSize(1);
    }

    /// Runs `body` with `file` unreadable to this user, then gives the permissions back. Runs only where the file
    /// system has POSIX permissions.
    private static void unreadable(final Path file, final ThrowingRunnable body) throws IOException {
        assumeTrue(Files.getFileAttributeView(file, PosixFileAttributeView.class) != null, "POSIX permissions");
        final Set<PosixFilePermission> was = Files.getPosixFilePermissions(file);
        Files.setPosixFilePermissions(file, Set.of());
        try {
            assumeTrue(!Files.isReadable(file), "a user that permissions do not stop");
            body.run();
        } finally {
            Files.setPosixFilePermissions(file, was);
        }
    }

    private JsonFile<List<String>> file() {
        return new JsonFile<>(dir.resolve("names.json"), "names", 1, new TypeRef<>() {
        });
    }

    /// Every write replaces the file by a move, so a new file key means the file was written again.
    private Object key(final JsonFile<?> f) throws IOException {
        return Files.readAttributes(f.path(), BasicFileAttributes.class).fileKey();
    }

    /// The files moved aside next to the store file.
    private List<Path> asides() throws IOException {
        try (final Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().startsWith("names.json.corrupt-")).toList();
        }
    }

    /// A step of a test that may throw.
    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws IOException;
    }
}
