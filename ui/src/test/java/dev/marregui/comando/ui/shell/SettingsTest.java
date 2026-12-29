package dev.marregui.comando.ui.shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.prefs.Preferences;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.comando.testkit.MemoryPreferences;
import dev.marregui.comando.ui.kit.theme.NamedTheme;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// [Settings] keeps comando's settings in a JSON file, migrating the earlier Java preferences once.
/// - The first open copies the earlier preferences typed, in key order, and leaves them as they were; the file wins
///   after.
/// - A change is written after flush, atomically, and read by the next window.
/// - Flush never waits for the disk; the newest values win, a failed write is made again, and closing writes the last,
///   a failed one once more, waiting once.
/// - A file that is no JSON is kept aside under a name of its own; one the disk does not give stays, unwritten.
/// - The file names its version; a later one is kept as it is, with what the user is told once.
/// - The checkpoint threshold is a percentage.
class SettingsTest {

    /// The earlier preferences, in memory: the test never touches the user's preferences store.
    private final Preferences legacy = new MemoryPreferences();

    /// Strings, negative integers and booleans from the earlier preferences arrive typed, are written as JSON numbers
    /// and booleans in key order, the node is left unchanged, and a later change to it is not read again.
    @Test
    void theFirstOpenCopiesTheEarlierPreferencesTypedAndLeavesThemAsTheyWere(@TempDir final Path home)
            throws Exception {
        legacy.put("theme.ground", "MIDNIGHT");
        legacy.put("theme.tint", "ELECTRIC_BLUE");
        legacy.putInt("window.width", 1728);
        legacy.putInt("window.y", -1044);
        legacy.putBoolean("sidebar.visible", false);
        final Path file = home.resolve("settings.json");

        final Settings s = Settings.open(file, legacy);
        s.close();
        assertThat(new WindowLayout(s).theme()).isEqualTo(NamedTheme.MIDNIGHT_BLUE);
        assertThat(s.getInt("window.y", 0)).isEqualTo(-1044);
        assertThat(s.getBoolean("sidebar.visible", true)).isFalse();
        assertThat(Files.readString(file)).as("numbers and booleans as JSON's, in key order")
                .contains("\"sidebar.visible\" : false").contains("\"window.width\" : 1728")
                .containsSubsequence("sidebar.visible", "theme.ground", "theme.tint", "window.width", "window.y");
        assertThat(legacy.get("theme.ground", null)).as("the preferences stay").isEqualTo("MIDNIGHT");

        legacy.put("theme.ground", "SLATE");
        assertThat(new WindowLayout(Settings.open(file, legacy)).theme()).as("read once: the file wins from then on")
                .isEqualTo(NamedTheme.MIDNIGHT_BLUE);
    }

    /// With nothing to migrate no file is written; a theme and Gradle tasks set through [WindowLayout] are read by a
    /// fresh open, and no temporary file is left.
    @Test
    void aChangeIsWrittenAtFlushAndReadByTheNextWindow(@TempDir final Path home) throws Exception {
        final Path file = home.resolve("settings.json");
        final Settings s = Settings.open(file, legacy);
        assertThat(file).as("nothing to copy, nothing written").doesNotExist();
        final WindowLayout layout = new WindowLayout(s);
        layout.gradleTasks(":app:run");
        layout.theme(NamedTheme.EVERGREEN_FOREST);
        layout.close();
        assertThat(new WindowLayout(Settings.open(file, legacy)).theme()).isEqualTo(NamedTheme.EVERGREEN_FOREST);
        assertThat(new WindowLayout(Settings.open(file, legacy)).gradleTasks()).isEqualTo(":app:run");
        assertThat(home.resolve("settings.json.tmp")).as("written beside, then moved").doesNotExist();
    }

    /// Malformed JSON gives empty settings and a word for the user; the bytes are kept under a name with the time,
    /// beside an earlier copy, and the next change is written.
    @Test
    void aFileThatIsNoJsonIsKeptAsideAndTheSettingsStartEmpty(@TempDir final Path home) throws Exception {
        final Path file = home.resolve("settings.json");
        final Path earlier = Files.writeString(home.resolve("settings.json.unreadable"), "an earlier copy");
        Files.writeString(file, "{ not json");
        final Settings s = Settings.open(file, legacy);
        assertThat(s.values()).isEmpty();
        assertThat(earlier).as("an earlier copy stays").hasContent("an earlier copy");
        try (final Stream<Path> kept = Files.list(home)) {
            assertThat(kept.filter(p -> !p.equals(earlier))).singleElement().satisfies(p -> {
                final String name = p.getFileName().toString();
                assertThat(name).startsWith("settings.json.unreadable-");
                assertThat(p).hasContent("{ not json");
                assertThat(s.refusal()).contains("settings.json is not valid JSON").contains(name);
            });
        }
        s.put("tools.gradle", "build");
        s.flush();
        s.close();
        assertThat(Settings.open(file, legacy).values()).containsOnlyKeys("tools.gradle");
    }

    /// The time in the name of a file kept aside is UTC, whatever zone the machine is in: here one 14 hours ahead.
    @Test
    void theNameOfAFileKeptAsideHoldsTheTimeInUtc(@TempDir final Path home) throws Exception {
        final Path file = Files.writeString(home.resolve("settings.json"), "{ not json");
        final TimeZone zone = TimeZone.getDefault();
        final LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
        TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"));
        try {
            Settings.open(file, legacy).close();
        } finally {
            TimeZone.setDefault(zone);
        }
        final String prefix = "settings.json.unreadable-";
        try (final Stream<Path> kept = Files.list(home)) {
            final String aside = kept.map(p -> p.getFileName().toString()).filter(n -> n.startsWith(prefix))
                    .findFirst().orElseThrow();
            final LocalDateTime named = LocalDateTime.parse(aside.substring(prefix.length()),
                    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
            assertThat(named).isBetween(before, LocalDateTime.now(ZoneOffset.UTC));
        }
    }

    /// A read the disk refuses (here a folder in the file's place) leaves what is there, says so, and writes nothing
    /// over it.
    @Test
    void aFileTheDiskDoesNotGiveStaysInItsPlaceAndIsNotWritten(@TempDir final Path home) throws Exception {
        final Path file = Files.createDirectory(home.resolve("settings.json"));
        final Settings s = Settings.open(file, legacy);
        assertThat(s.values()).isEmpty();
        assertThat(s.refusal()).contains("settings.json could not be read");
        s.put("tools.gradle", "build");
        s.flush();
        s.close();
        try (final Stream<Path> kept = Files.list(home)) {
            assertThat(kept).as("nothing moved, nothing written").containsExactly(file);
        }
        assertThat(file).isEmptyDirectory();
    }

    /// The file names its schema's version first (record 133); a file of a later version is kept as it is, its values
    /// not read, and nothing written over it.
    @Test
    void theFileNamesItsVersionAndALaterOneIsKeptAsItIs(@TempDir final Path home) throws Exception {
        final Path file = home.resolve("settings.json");
        final Settings s = Settings.open(file, legacy);
        s.put("tools.gradle", "build");
        s.flush();
        s.close();
        assertThat(Files.readString(file)).containsSubsequence("\"version\" : 1", "\"tools.gradle\" : \"build\"");
        assertThat(Settings.open(file, legacy).values()).as("the version is no setting")
                .containsOnlyKeys("tools.gradle");
        assertThat(Settings.open(file, legacy).refusal()).as("its own version reads").isEmpty();

        final String later = "{\"version\": 2, \"tools.gradle\": \"check\"}";
        Files.writeString(file, later);
        final Settings newer = Settings.open(file, legacy);
        assertThat(newer.values()).isEmpty();
        assertThat(newer.refusal()).as("what the user is told once")
                .isEqualTo("settings.json is of version 2, written by a later comando;"
                + " this one reads version 1. It is kept as it is and nothing is saved to it until a comando that "
                + "reads it runs;"
                + " the window runs on its defaults");
        newer.put("tools.gradle", "test");
        newer.flush();
        newer.close();
        assertThat(Files.readString(file)).isEqualTo(later);
    }

    /// A disk that does not answer holds the writer, never the thread that flushes: three flushes return while the
    /// first write hangs, and once the disk answers the last values alone are written after it.
    @Test
    @Timeout(20)
    void aFlushDoesNotWaitForTheDiskAndTheNewestValuesAreWrittenLast(@TempDir final Path home) throws Exception {
        final CountDownLatch writing = new CountDownLatch(1);
        final CountDownLatch answered = new CountDownLatch(1);
        final List<String> written = new CopyOnWriteArrayList<>();
        final Settings s = Settings.open(home.resolve("settings.json"), legacy, (_, bytes) -> {
            writing.countDown();
            awaitQuietly(answered);
            written.add(new String(bytes));
        });
        s.put("tools.gradle", "first");
        s.flush();
        assertThat(writing.await(10, TimeUnit.SECONDS)).as("the first write is under way").isTrue();
        s.put("tools.gradle", "second");
        s.flush();
        s.put("tools.gradle", "third");
        s.flush();
        assertThat(written).as("the flushes returned with the disk still silent").isEmpty();

        answered.countDown();
        s.close();
        assertThat(written).hasSize(2).last().asString().contains("third");
    }

    /// A write the disk refused is made again by the next flush, though nothing changed since.
    @Test
    @Timeout(20)
    void aWriteThatFailedIsMadeAgainByTheNextFlush(@TempDir final Path home) throws Exception {
        final AtomicBoolean full = new AtomicBoolean(true);
        final CountDownLatch refused = new CountDownLatch(1);
        final List<String> written = new CopyOnWriteArrayList<>();
        final Settings s = Settings.open(home.resolve("settings.json"), legacy, (_, bytes) -> {
            if (full.get()) {
                refused.countDown();
                throw new IOException("disk full");
            }
            written.add(new String(bytes));
        });
        s.put("tools.gradle", "build");
        s.flush();
        assertThat(refused.await(10, TimeUnit.SECONDS)).isTrue();
        full.set(false);
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            s.flush();
            return !written.isEmpty();
        });
        s.close();
        assertThat(written.getFirst()).contains("build");
    }

    /// A write that ends in an `Error` is made again by the next flush, as one the disk refused is.
    @Test
    @Timeout(20)
    void aWriteThatEndsInAnErrorIsMadeAgainByTheNextFlush(@TempDir final Path home) {
        final AtomicInteger calls = new AtomicInteger();
        final List<String> written = new CopyOnWriteArrayList<>();
        final Settings s = Settings.open(home.resolve("settings.json"), legacy, (_, bytes) -> {
            if (calls.incrementAndGet() == 1) {
                throw new AssertionError("simulated error");
            }
            written.add(new String(bytes));
        });
        s.put("tools.gradle", "build");
        // the simulated Error ends the writer's thread uncaught, which is no failure of the test
        await().dontCatchUncaughtExceptions().atMost(Duration.ofSeconds(10)).until(() -> {
            s.flush();
            return !written.isEmpty();
        });
        s.close();
        assertThat(written.getFirst()).contains("build");
    }

    /// The write under way at quit fails, the teardown's flush having found nothing changed: closing makes it once
    /// more, whether the disk refused it or it ended in an `Error`.
    @ParameterizedTest(name = "an Error: {0}")
    @ValueSource(booleans = {false, true})
    @Timeout(20)
    void aWriteUnderWayThatFailsAtCloseIsMadeOnceMore(final boolean error, @TempDir final Path home)
            throws Exception {
        final CountDownLatch writing = new CountDownLatch(1);
        final CountDownLatch answered = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final List<String> written = new CopyOnWriteArrayList<>();
        final Settings s = Settings.open(home.resolve("settings.json"), legacy, (_, bytes) -> {
            if (calls.incrementAndGet() == 1) {
                writing.countDown();
                awaitQuietly(answered);
                if (error) {
                    throw new AssertionError("simulated error");
                }
                throw new IOException("busy");
            }
            written.add(new String(bytes));
        });
        s.put("tools.gradle", "build");
        s.flush();
        assertThat(writing.await(10, TimeUnit.SECONDS)).as("the write is under way").isTrue();
        s.flush();
        final Thread closing = Thread.ofPlatform().name("SettingsTest-close").start(s::close);
        await().atMost(Duration.ofSeconds(10)).until(() -> closing.getState() == Thread.State.TIMED_WAITING);
        answered.countDown();
        assertThat(closing.join(Duration.ofSeconds(10))).as("closed").isTrue();
        assertThat(written).singleElement().asString().contains("build");
    }

    /// A disk that refuses every write: closing makes the one that failed once more and gives up; one that succeeded is
    /// not made again.
    @Test
    @Timeout(20)
    void closingTriesAFailedWriteOnceAndAWrittenOneNotAtAll(@TempDir final Path home) {
        final AtomicInteger refused = new AtomicInteger();
        final Settings failing = Settings.open(home.resolve("failing.json"), legacy, (_, _) -> {
            refused.incrementAndGet();
            throw new IOException("disk full");
        });
        failing.put("tools.gradle", "build");
        failing.flush();
        failing.close();
        assertThat(refused).hasValue(2);

        final AtomicInteger written = new AtomicInteger();
        final Settings writing = Settings.open(home.resolve("settings.json"), legacy,
                (_, _) -> written.incrementAndGet());
        writing.put("tools.gradle", "build");
        writing.flush();
        writing.close();
        assertThat(written).hasValue(1);
    }

    /// A disk that never answers and takes no interrupt, as one that hangs in the kernel: the first close waits its
    /// bound, the second returns at once.
    @Test
    @Timeout(20)
    void theSecondCloseDoesNotWaitAgain(@TempDir final Path home) {
        final CountDownLatch released = new CountDownLatch(1);
        final Settings s = Settings.open(home.resolve("settings.json"), legacy, (_, _) -> {
            boolean open = false;
            while (!open) {
                try {
                    open = released.await(15, TimeUnit.SECONDS);
                } catch (final InterruptedException _) {
                    // waits on, as the disk does
                }
            }
        });
        s.put("tools.gradle", "build");
        s.flush();
        s.close();
        final long startNanos = System.nanoTime();
        s.close();
        final Duration second = Duration.ofNanos(System.nanoTime() - startNanos);
        released.countDown();
        assertThat(second).as("the second close").isLessThan(Settings.CLOSE_BOUND.dividedBy(2));
    }

    /// A disk that never answers holds the close no longer than its bound, and what is under way is interrupted: the
    /// disk gives up long after the bound, so a close that waited for it would show.
    @Test
    @Timeout(20)
    void aDiskThatNeverAnswersDoesNotHoldTheClose(@TempDir final Path home) throws Exception {
        final CountDownLatch writing = new CountDownLatch(1);
        final CountDownLatch never = new CountDownLatch(1);
        final AtomicBoolean interrupted = new AtomicBoolean();
        final Settings s = Settings.open(home.resolve("settings.json"), legacy, (_, _) -> {
            writing.countDown();
            try {
                never.await(15, TimeUnit.SECONDS);
            } catch (final InterruptedException _) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            }
        });
        s.put("tools.gradle", "build");
        s.flush();
        assertThat(writing.await(10, TimeUnit.SECONDS)).as("the write is under way").isTrue();
        final long startNanos = System.nanoTime();
        s.close();
        final Duration closing = Duration.ofNanos(System.nanoTime() - startNanos);
        // five seconds for a loaded machine, still well short of the disk's fifteen
        assertThat(closing).as("the close").isLessThan(Settings.CLOSE_BOUND.plusSeconds(5));
        await().atMost(Duration.ofSeconds(10)).untilTrue(interrupted);
    }

    /// A slow disk, each write taking over half the time closing gives one: closed with a write under way and newer
    /// values waiting, the settings still write those, once, though the two together take longer than one is given.
    @Test
    @Timeout(20)
    void closingWritesTheNewestValuesAfterASlowWriteUnderWay(@TempDir final Path home) throws Exception {
        final long slowMillis = Settings.CLOSE_BOUND.toMillis() * 3 / 5;
        final CountDownLatch writing = new CountDownLatch(1);
        final CountDownLatch never = new CountDownLatch(1);
        final List<String> written = new CopyOnWriteArrayList<>();
        final Settings s = Settings.open(home.resolve("settings.json"), legacy, (_, bytes) -> {
            writing.countDown();
            try {
                never.await(slowMillis, TimeUnit.MILLISECONDS);
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                throw new IOException("given up");
            }
            written.add(new String(bytes));
        });
        s.put("tools.gradle", "first");
        s.flush();
        assertThat(writing.await(10, TimeUnit.SECONDS)).as("the first write is under way").isTrue();
        s.put("tools.gradle", "second");
        s.flush();
        s.put("tools.gradle", "third");
        s.flush();
        s.close();
        assertThat(written).hasSize(2).last().asString().contains("third");
    }

    /// The checkpoint threshold is a share of the context window in percent, 40 until chosen (record 129), 10 to 100;
    /// the token count an earlier version kept is not read, and a choice removes it.
    @Test
    void theCheckpointThresholdIsAPercentageAndTheOldTokenCountIsNotRead(@TempDir final Path home) {
        final Settings s = Settings.open(home.resolve("settings.json"), legacy);
        s.putInt(WindowLayout.CHECKPOINT_THRESHOLD_TOKENS, 400_000);
        final WindowLayout layout = new WindowLayout(s);
        assertThat(layout.checkpointThreshold()).isEqualTo(40);
        layout.checkpointThreshold(55);
        layout.close();
        assertThat(new WindowLayout(Settings.open(home.resolve("settings.json"), legacy)).checkpointThreshold())
                .isEqualTo(55);
        assertThat(s.values()).doesNotContainKey(WindowLayout.CHECKPOINT_THRESHOLD_TOKENS);
        layout.checkpointThreshold(250);
        assertThat(layout.checkpointThreshold()).as("at most the whole window").isEqualTo(100);
        s.putInt(WindowLayout.CHECKPOINT_THRESHOLD, 0);
        assertThat(layout.checkpointThreshold()).as("an earlier version's 0, no checkpoint, reads as the minimum")
                .isEqualTo(10);
        layout.checkpointThreshold(5);
        assertThat(layout.checkpointThreshold()).as("at least the minimum").isEqualTo(10);
    }

    /// Whether `latch` opened within a bound; false when the wait was interrupted, as the close does.
    private static boolean awaitQuietly(final CountDownLatch latch) {
        try {
            return latch.await(15, TimeUnit.SECONDS);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
