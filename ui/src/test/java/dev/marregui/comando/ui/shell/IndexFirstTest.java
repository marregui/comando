package dev.marregui.comando.ui.shell;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.view.DayIndex;
import dev.marregui.comando.testkit.RecordingSink;
import dev.marregui.comando.ui.PanelTexts;

import static org.assertj.core.api.Assertions.assertThat;

/// [IndexFirst] regenerates the kit's newest day index before the panel on it comes forward or back.
/// - The tool runs, the store looks at the panels' files and the panel takes the new text, and only then does what
///   opens the panel run, on the EDT: the panel never shows the old text first.
/// - A tool that fails is told in a warning, and the panel still opens, on the file as it is.
/// - Any other file opens at once; an older day folder's index without the tool.
class IndexFirstTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    private final RecordingSink sink = new RecordingSink();
    /// What happened, in order: the store's look, the panel's taking of the text, the opening.
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final CountDownLatch opened = new CountDownLatch(1);

    /// A store whose look reports the file's text to the panel on the EDT, as the store's listener does.
    private final PanelTexts texts = new PanelTexts() {
        @Override
        public String load(final PanelId panel) {
            return "";
        }

        @Override
        public void changed(final PanelId panel, final String text) {
        }

        @Override
        public void forget(final PanelId panel) {
        }

        @Override
        public CompletableFuture<Void> checkNow() {
            final String text = read(index);
            events.add("looked");
            SwingUtilities.invokeLater(() -> events.add("panel took " + text));
            return CompletableFuture.completedFuture(null);
        }
    };
    @TempDir
    private Path dir;
    private Path kit;
    private Path index;
    private Path older;

    @BeforeEach
    void dayFolders() throws IOException {
        kit = Files.createDirectories(dir.resolve("kit"));
        final Path scratchpad = Files.createDirectories(kit.resolve("BRAIN").resolve("SCRATCHPAD"));
        older = Files.writeString(Files.createDirectories(scratchpad.resolve("2026-12-10")).resolve("INDEX.md"), "old");
        index = Files.writeString(Files.createDirectories(scratchpad.resolve("2026-12-11")).resolve("INDEX.md"), "old");
    }

    /// The tool rewrites the index, the store looks, the panel takes the new text, and only then, on the EDT, does
    /// the panel open: it finds the new text, and nothing showed the old one.
    @Test
    void theIndexIsRegeneratedAndTakenBeforeThePanelOpens() throws Exception {
        tool("printf fresh > '" + index + "'");

        open(index);

        assertThat(opened.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(events).containsExactly("looked", "panel took fresh", "opened on the EDT with fresh");
        assertThat(sink.of(Intent.Notify.class)).isEmpty();
    }

    /// A tool that fails leaves the file as it is: a warning says why, and the panel still opens.
    @Test
    void aFailedToolIsToldAndThePanelStillOpens() throws Exception {
        tool("echo 'cdb is locked' >&2; exit 3");

        open(index);

        assertThat(opened.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(events).last().isEqualTo("opened on the EDT with old");
        final Intent.Notify told = sink.await(Intent.Notify.class, WAIT);
        assertThat(told.level()).isEqualTo(Notice.Level.WARN);
        assertThat(told.text()).isEqualTo("INDEX.md opened as it is: the view could not be regenerated: "
                + "task-index snapshot exited with 3: cdb is locked");
    }

    /// Another file opens at once, before the call returns; an older day folder's index opens without the tool and
    /// without a look at the panels' files.
    @Test
    void anyOtherFileOpensWithoutTheTool() throws Exception {
        final Path ran = dir.resolve("ran");
        tool("touch '" + ran + "'");
        final Path notes = Files.writeString(index.resolveSibling("NOTES.md"), "notes");

        final List<String> atReturn = new CopyOnWriteArrayList<>();
        SwingUtilities.invokeAndWait(() -> {
            first().open(notes, () -> events.add("notes opened"));
            atReturn.addAll(events);
        });
        assertThat(atReturn).containsExactly("notes opened");
        open(older);

        assertThat(opened.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(events).containsExactly("notes opened", "opened on the EDT with old");
        assertThat(ran).doesNotExist();
        assertThat(sink.intents()).isEmpty();
    }

    private static String read(final Path file) {
        try {
            return Files.readString(file);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private IndexFirst first() {
        return new IndexFirst(() -> new DayIndex(kit, kit.resolve("BRAIN"), WAIT), sink, texts);
    }

    /// Opens `file` from the EDT, as the window does, and records what the opening found.
    private void open(final Path file) throws Exception {
        SwingUtilities.invokeAndWait(() -> first().open(file, () -> {
            events.add((SwingUtilities.isEventDispatchThread() ? "opened on the EDT with " : "opened elsewhere with ")
                    + read(file));
            opened.countDown();
        }));
    }

    private void tool(final String body) throws IOException {
        final Path t = Files.createDirectories(kit.resolve("tools").resolve("task-index")).resolve("task-index");
        Files.writeString(t, "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rwx------"));
    }
}
