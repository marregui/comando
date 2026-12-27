package dev.marregui.comando.app;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.ui.PanelTexts;

import static org.assertj.core.api.Assertions.assertThat;

/// What [Store] answers when an [Error] ends the work asked of it: the caller gets the reason as for any other failure,
/// since it waits for the answer and refuses the file until it has one. The error is logged, for the writer's executor
/// keeps what its tasks throw where nobody reads it, and the writer goes on.
class StoreAnswersAfterAnErrorTest {

    private static final long WAIT_SECONDS = 5;

    @TempDir
    Path home;

    /// A write that ends in an error answers its reason and logs it; the next write of the same store writes its file.
    @Test
    void aWriteEndedByAnErrorIsAnsweredAndTheNextOneIsWritten() throws Exception {
        final OutOfMemoryError error = new OutOfMemoryError("simulated");
        final Path file = home.resolve("a.md");
        try (final Store store = new Store(home); final Logged logged = new Logged()) {
            store.load();
            assertThat(store.write(failing(error), "x").get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo("simulated");
            assertThat(store.write(file, "# a\n").get(WAIT_SECONDS, TimeUnit.SECONDS)).isNull();
            assertThat(logged.thrown).containsExactly(error);
        }
        assertThat(Files.readString(file)).isEqualTo("# a\n");
    }

    /// An open that ends in an error is refused with its reason, and the next one binds its file.
    @Test
    void anOpenEndedByAnErrorIsRefusedAndTheNextOneIsBound() throws Exception {
        final OutOfMemoryError error = new OutOfMemoryError("simulated");
        final Path file = Files.writeString(home.resolve("a.md"), "# a\n");
        try (final Store store = new Store(home); final Logged logged = new Logged()) {
            store.load();
            assertThat(store.open(new PanelId("p"), failing(error)).get(WAIT_SECONDS, TimeUnit.SECONDS))
                    .isEqualTo(PanelTexts.Opened.refused("simulated"));
            assertThat(store.open(new PanelId("q"), file).get(WAIT_SECONDS, TimeUnit.SECONDS))
                    .isEqualTo(PanelTexts.Opened.BOUND);
            assertThat(logged.thrown).containsExactly(error);
        }
    }

    /// A save that ends in an error, here one the listener of its notices throws, answers its reason; with the cause
    /// gone the next save completes.
    @Test
    void aSaveEndedByAnErrorIsAnsweredAndTheNextOneCompletes() throws Exception {
        final OutOfMemoryError error = new OutOfMemoryError("simulated");
        final Path panels = home.resolve("panels.json");
        try (final Store store = new Store(home); final Logged logged = new Logged()) {
            store.load();
            Files.deleteIfExists(panels);
            // a non-empty directory where the file goes: the replacing move cannot remove it
            Files.createDirectory(panels);
            Files.writeString(panels.resolve("keep"), "x");
            store.onNotice(_ -> {
                throw error;
            });
            assertThat(store.saveNow().get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo("simulated");
            Files.delete(panels.resolve("keep"));
            Files.delete(panels);
            assertThat(store.saveNow().get(WAIT_SECONDS, TimeUnit.SECONDS)).isNull();
            assertThat(logged.thrown).contains(error);
        }
    }

    /// A path whose every method but `toString` throws `error`.
    private static Path failing(final Error error) {
        return (Path) Proxy.newProxyInstance(Path.class.getClassLoader(), new Class<?>[]{Path.class},
                (_, method, _) -> {
                    if (method.getName().equals("toString")) {
                        return "failing";
                    }
                    throw error;
                });
    }

    /// What [Store] logs with a throwable until it is closed.
    private static final class Logged extends Handler implements AutoCloseable {

        private final Logger log = Logger.getLogger(Store.class.getName());
        private final List<Throwable> thrown = new CopyOnWriteArrayList<>();

        Logged() {
            log.addHandler(this);
        }

        @Override
        public void close() {
            log.removeHandler(this);
        }

        @Override
        public void flush() {
        }

        @Override
        public void publish(final LogRecord line) {
            if (line.getThrown() != null) {
                thrown.add(line.getThrown());
            }
        }
    }
}
