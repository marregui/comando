package dev.marregui.comando.tools;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.console.ConsoleRegistry;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.FolderRoot;

import static org.assertj.core.api.Assertions.assertThat;

/// A folder read asked for by [ToolsAdapter#readFolders] is answered, also while another read of the folder runs.
class ForcedFolderReadTest {

    private static final int ROUNDS = 3_000;
    private static final int FILES = 40;

    /// Each round asks for `a` while an earlier call is about to read `a` again for changes only. The tree never
    /// changes, so only the reads asked for send it, and each of them must.
    @Test
    void aReadAskedForIsAnsweredWhileAnotherReadOfTheFolderRuns(@TempDir final Path dir) throws Exception {
        final FolderRoot a = root("A", Files.createDirectories(dir.resolve("a")));
        final FolderRoot b = root("B", Files.createDirectories(dir.resolve("b")));
        for (int i = 0; i < FILES; i++) {
            Files.writeString(dir.resolve("a").resolve("f" + i + ".md"), "x");
        }
        final Semaphore sentA = new Semaphore(0);
        final AtomicReference<ToolsAdapter> adapter = new AtomicReference<>();
        try (final ToolsAdapter tools = new ToolsAdapter(intent -> {
            if (intent instanceof final Intent.FolderLoaded loaded) {
                if (loaded.folder().equals(a)) {
                    sentA.release();
                } else {
                    // the first call's read for changes of a comes next: the read asked for here overlaps it
                    adapter.get().readFolders(List.of(a));
                }
            }
        }, new ConsoleRegistry(), () -> new ToolSettings(Optional.empty(), System.getProperty("java.home")))) {
            adapter.set(tools);
            for (int round = 0; round < ROUNDS; round++) {
                tools.readFolders(List.of(a, b));
                assertThat(sentA.tryAcquire(2, 5, TimeUnit.SECONDS))
                        .as("both reads of a are answered [round=%d, sent=%d]", round, sentA.availablePermits())
                        .isTrue();
            }
        }
    }

    private static FolderRoot root(final String name, final Path path) {
        return new FolderRoot(name, path.toString(), "", List.of(), "scratchpad", true, "");
    }
}
