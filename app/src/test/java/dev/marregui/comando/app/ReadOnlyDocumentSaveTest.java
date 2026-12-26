package dev.marregui.comando.app;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.state.PanelState;

import static org.assertj.core.api.Assertions.assertThat;

/// A save of a document its owner made read-only.
class ReadOnlyDocumentSaveTest {

    /// The save is refused and told, the file stays as it was with no temporary file beside it, the panel keeps its
    /// text over a restart, and the text is saved once the file may be written.
    @Test
    void aReadOnlyDocumentRefusesTheSaveAndKeepsTheText(@TempDir final Path home) throws Exception {
        final Path file = Files.writeString(Files.createDirectories(home.resolve("docs")).resolve("PLAN.md"), "one");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--r--r--"));
        final PanelId id = new PanelId("d");
        final PanelState panel = new PanelState(id, "PLAN.md", "", "");
        final List<String> notices = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onNotice(notices::add);
            store.load();
            store.open(id, file).get(5, TimeUnit.SECONDS);
            store.savePanels(List.of(panel), List.of());
            store.changed(id, "two");
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(Files.readString(file)).isEqualTo("one");
            assertThat(notices).anyMatch(n -> n.startsWith("Cannot write"));
            assertThat(file.getParent().toFile().list()).containsExactly("PLAN.md");
        }
        try (final Store store = new Store(home)) {
            store.onNotice(notices::add);
            store.load();
            assertThat(store.load(id)).isEqualTo("two");
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
            store.savePanels(List.of(panel), List.of());
            store.changed(id, "two, again");
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(Files.readString(file)).isEqualTo("two, again");
        }
    }
}
