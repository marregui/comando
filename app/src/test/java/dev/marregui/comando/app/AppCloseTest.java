package dev.marregui.comando.app;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.DiskThread;
import dev.marregui.comando.core.model.AtomicFiles;
import dev.marregui.comando.core.model.KitRoot;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.testkit.Swing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/// [App#closeAll] closes every part, the last created first, whatever one of them throws; a start that fails rolls back
/// through it. The close waits, for a bound, until the files the event thread left on their way to the disk are
/// written, and one that cannot be written after that thread has gone on is told in a notice.
class AppCloseTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    /// A part whose close throws an `Exception` or an `Error` does not stop the parts after it: every part closes, in
    /// reverse order; the first `Error` is rethrown once all have closed, a later one suppressed in it.
    @Test
    void aPartThatThrowsAnErrorStopsNoOtherPartsClose() {
        final List<String> closed = new ArrayList<>();
        final Deque<AutoCloseable> owned = new ArrayDeque<>();
        owned.push(() -> closed.add("store"));
        owned.push(() -> {
            closed.add("claude");
            throw new LinkageError("a class that cannot load");
        });
        owned.push(() -> {
            closed.add("tools");
            throw new IllegalStateException("a part that fails");
        });
        owned.push(() -> {
            closed.add("peers");
            throw new AssertionError("a second error");
        });

        assertThatThrownBy(() -> App.closeAll(owned)).isInstanceOf(AssertionError.class).hasMessage("a second error")
                .satisfies(e -> assertThat(e.getSuppressed()).extracting(Throwable::getMessage)
                        .containsExactly("a class that cannot load"));
        assertThat(closed).containsExactly("peers", "tools", "claude", "store");
        assertThat(owned).isEmpty();
    }

    /// A start that fails before the window exists rolls back what it built and reports its own cause: here the intent
    /// log cannot open, its folder being a file. The constructor rethrows the log's failure, not a
    /// `NullPointerException` from the window it never built, and the first part it owned, the root it set with
    /// `KitRoot.use`, is closed: the root before it is back.
    @Test
    void aStartThatFailsBeforeTheWindowRollsBackAndReportsItsCause(@TempDir final Path home) throws Exception {
        final KitRoot outer = KitRoot.current();
        final KitRoot before = KitRoot.plain(home.resolve("before"));
        KitRoot.use(before);
        try {
            assertThat(failureOfAStartOn(home))
                    .as("the start's own failure is reported").isInstanceOf(UncheckedIOException.class)
                    .hasMessageContaining("intent log");
            assertThat(KitRoot.current()).as("the rollback closed the first part it owned: the root before it is back")
                    .isSameAs(before);
        } finally {
            KitRoot.use(outer);
        }
    }

    /// A file the event thread left on a held disk is still the old one as the application starts to close. The disk
    /// answers while the close waits for it, and the file is the new one when the close returns.
    @Test
    void aFileLeftBehindIsWholeOnceTheCloseReturns(@TempDir final Path home) throws Exception {
        final Path file = Files.writeString(home.resolve("left.json"), "old");
        haveTheStoreWriteNothing(home);
        final CompletableFuture<String> atReturn = new CompletableFuture<>();
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = holdTheDisk(release);
        try {
            writeOnTheEventThread(file, "new");
            assertThat(file).as("while the disk is held").hasContent("old");
            final Thread closing = Thread.ofPlatform().daemon().name("test-close").start(() -> {
                try {
                    failureOfAStartOn(home);
                    atReturn.complete(Files.readString(file));
                } catch (final IOException e) {
                    atReturn.completeExceptionally(e);
                }
            });
            Awaitility.await("the close waits for the disk, or has returned").atMost(WAIT)
                    .until(() -> atReturn.isDone() || List.of(closing.getStackTrace()).stream()
                            .anyMatch(f -> f.getClassName().equals(DiskThread.class.getName())
                                    && f.getMethodName().equals("drain")));
        } finally {
            release.countDown();
        }
        assertThat(atReturn.get(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isEqualTo("new");
        assertThat(holder.join(WAIT)).isTrue();
    }

    /// A disk that does not answer keeps the close for its bound and no longer: the file the event thread left is still
    /// the old one, whole, and the log says that writes were left.
    @Test
    void aDiskThatDoesNotAnswerKeepsTheCloseForItsBoundAlone(@TempDir final Path home) throws Exception {
        final Path file = Files.writeString(home.resolve("left.json"), "old");
        haveTheStoreWriteNothing(home);
        final List<String> logged = new CopyOnWriteArrayList<>();
        final Handler handler = new Handler() {
            @Override
            public void publish(final LogRecord line) {
                logged.add(line.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        final Logger log = Logger.getLogger(DiskThread.class.getName());
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = holdTheDisk(release);
        log.addHandler(handler);
        try {
            writeOnTheEventThread(file, "new");
            final long startNanos = System.nanoTime();
            failureOfAStartOn(home);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos))
                    .isBetween(App.DISK_DRAIN_MILLIS, 3 * App.DISK_DRAIN_MILLIS);
            assertThat(file).hasContent("old");
            assertThat(logged).anyMatch(line -> line.startsWith("the disk did not take every write in time"));
        } finally {
            log.removeHandler(handler);
            release.countDown();
        }
        assertThat(holder.join(WAIT)).isTrue();
        assertThat(DiskThread.shared().drain(WAIT.toMillis())).isTrue();
        assertThat(file).as("once the disk answers").hasContent("new");
    }

    /// A file that cannot be written after the event thread has gone on gives one warning that names it and says why;
    /// none once the part that tells of it has closed.
    @Test
    void aFileThatFailsAfterItsWriterReturnedIsToldInANotice(@TempDir final Path home) throws Exception {
        final Path file = home.resolve("left.json");
        final List<Intent> told = new CopyOnWriteArrayList<>();
        try (AutoCloseable _ = App.tellLateFailures(told::add)) {
            failLate(file);
        }
        assertThat(told).containsExactly(
                new Intent.Notify(Notice.Level.WARN, "Cannot write " + file + ": disk gone", false));
        failLate(file);
        assertThat(told).as("after the part closed").hasSize(1);
    }

    /// Has a write of `file` fail after it has returned to the event thread, and returns once it has.
    static void failLate(final Path file) throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = holdTheDisk(release);
        try {
            Swing.onEdt(() -> {
                AtomicFiles.write(file, new byte[0], (_, _, _) -> {
                    throw new IOException("disk gone");
                });
                return null;
            });
        } finally {
            release.countDown();
        }
        assertThat(holder.join(WAIT)).isTrue();
        assertThat(DiskThread.shared().drain(WAIT.toMillis())).isTrue();
    }

    /// Writes `file` on the event thread, the one writer that leaves a slow disk's work behind. The application says
    /// which thread that is once its intent log is open, which the starts of these tests do not reach, so it is said
    /// here as the application says it.
    private static void writeOnTheEventThread(final Path file, final String text) throws Exception {
        try (AutoCloseable _ = App.tellLateFailures(_ -> { })) {
            Swing.onEdt(() -> {
                AtomicFiles.writeString(file, text);
                return null;
            });
        }
    }

    /// What a start on `home` throws whose intent log cannot open, its folder being a file: it closes what it built.
    private static Throwable failureOfAStartOn(final Path home) throws IOException {
        final Path data = Files.createDirectories(home.resolve("data"));
        Files.writeString(data.resolve("logs"), "a file where the logs folder goes");
        return catchThrowable(() -> new App(new AppConfig(data, home.resolve("no-claude").toString(),
                home.resolve("projects"), true), "rollback", () -> { }));
    }

    /// Leaves in `home` what a first start writes, its sessions of a later version: the next start keeps its files
    /// as they are, so its store has no write of its own to wait for on a held disk.
    private static void haveTheStoreWriteNothing(final Path home) throws IOException {
        failureOfAStartOn(home);
        assertThat(home.resolve("data/panels.json")).exists();
        Files.writeString(home.resolve("data/sessions.json"), """
                {"version": 99, "sessions": []}""");
    }

    /// Has a virtual thread, whose bound is long, hold the disk thread until `release` opens; returns once it does.
    private static Thread holdTheDisk(final CountDownLatch release) throws InterruptedException {
        final CountDownLatch held = new CountDownLatch(1);
        final Thread holder = Thread.ofVirtual().name("test-holder").start(() -> {
            try {
                DiskThread.shared().run("held", () -> {
                    held.countDown();
                    try {
                        release.await(WAIT.toMillis(), TimeUnit.MILLISECONDS);
                    } catch (final InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                }, () -> { }, _ -> { });
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        assertThat(held.await(WAIT.toMillis(), TimeUnit.MILLISECONDS)).as("the disk is held").isTrue();
        return holder;
    }
}
