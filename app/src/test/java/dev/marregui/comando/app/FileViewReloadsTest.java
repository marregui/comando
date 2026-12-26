package dev.marregui.comando.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ViewState;
import dev.marregui.comando.core.view.FileView;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.States;

import static org.assertj.core.api.Assertions.assertThat;

/// [FileViewReloads] keeps a file view in step with its file, driven one look at a time.
///
/// - A file replaced on disk is read again once it holds still for one look, and its view, pinned and moved or not,
///   shows the new content; one replace reloads it once.
/// - A file written in steps between looks reloads once, with the last content.
/// - A file deleted leaves its view showing what it last read, and nothing is thrown.
/// - A view of no file is never touched.
/// - The file is compared with what the view shows, with the reducer applying each reload later, as the loop does: a
///   change between the read that opened a view and the first look still shows, and so does a write that lands while
///   a reload waits to be applied.
/// - A file caught holding bytes that are no text keeps its view's text and is still followed.
/// - A file that never holds still is read anyway at the most looks a change waits.
/// - A look that fails does not end the looks that follow.
class FileViewReloadsTest {

    private static final long ID = 7;

    private final Reducer reducer = new Reducer(new FakeClock());
    private final List<Intent.ReloadView> reloads = new ArrayList<>();
    /// The reloads dispatched and not yet applied: the loop applies an intent after its dispatch returns.
    private final List<Intent> queued = new ArrayList<>();
    private final FileViewReloads looks = new FileViewReloads(this::apply, () -> this.state);
    @TempDir
    private Path dir;
    private AppState state = States.twoPanels();

    @AfterEach
    void close() {
        looks.close();
    }

    /// `INDEX.md` replaced atomically by a file of the same size reloads its pinned view, moved to the lower panel,
    /// once, after the change held still for one look; more looks change nothing.
    @Test
    void aFileReplacedOnDiskReloadsItsViewOnce() throws IOException {
        final Path file = Files.writeString(dir.resolve("INDEX.md"), "# one");
        show(new ViewState(ID, "INDEX.md", FileView.read(file, 0).spec(), Placement.SIDE, true, "", 0)
                .placed(Placement.LOWER));
        look(1);

        replace(file, "# two");
        look(1);
        assertThat(reloads).as("the change has not held still yet").isEmpty();
        look(4);

        assertThat(reloads).hasSize(1);
        assertThat(shown()).isEqualTo(new ViewSpec.Markdown("# two", file.toString()));
        final ViewState v = state.view(ID).orElseThrow();
        assertThat(v.pinned()).isTrue();
        assertThat(v.placement()).isEqualTo(Placement.LOWER);
        assertThat(v.version()).isEqualTo(1);
    }

    /// A text view at line 12 whose file is written twice between looks reloads once, with the last content, at its
    /// line.
    @Test
    void aFileWrittenInStepsReloadsOnceWithItsLastContent() throws IOException {
        final Path file = Files.writeString(dir.resolve("A.java"), "class A {}");
        show(new ViewState(ID, "A.java", FileView.read(file, 12).spec(), Placement.SIDE, false, "", 0));
        look(1);

        Files.writeString(file, "class A {");
        look(1);
        Files.writeString(file, "class A { int b; }");
        look(4);

        assertThat(reloads).hasSize(1);
        assertThat(shown()).isEqualTo(new ViewSpec.Text(file.toString(), "class A { int b; }", "java", 12, true, true));
    }

    /// A file deleted leaves its view as it was, through many looks; written again, the view follows it again.
    @Test
    void aFileDeletedLeavesItsViewAsItWas() throws IOException {
        final Path file = Files.writeString(dir.resolve("INDEX.md"), "# one");
        final ViewSpec before = FileView.read(file, 0).spec();
        show(new ViewState(ID, "INDEX.md", before, Placement.SIDE, false, "", 0));
        look(1);

        Files.delete(file);
        look(5);
        assertThat(reloads).isEmpty();
        assertThat(shown()).isEqualTo(before);

        Files.writeString(file, "# back");
        look(3);
        assertThat(shown()).isEqualTo(new ViewSpec.Markdown("# back", file.toString()));
    }

    /// A Markdown view of no file, and a text view that names a path it was not read from, are never read again.
    @Test
    void aViewOfNoFileIsNeverTouched() throws IOException {
        final Path file = Files.writeString(dir.resolve("notes.md"), "# one");
        show(new ViewState(ID, "notes", new ViewSpec.Markdown("# shown"), Placement.SIDE, false, "", 0));
        look(1);
        replace(file, "# two");
        look(3);
        final ViewSpec typed = new ViewSpec.Text(file.toString(), "x", "md", 0);
        show(new ViewState(ID, "notes", typed, Placement.SIDE, false, "", 0));
        look(1);
        replace(file, "# three");
        look(3);

        assertThat(reloads).isEmpty();
    }

    /// `INDEX.md` rewritten by another session after the read that opened its view and before the first look: the
    /// view shows the new index within two looks.
    @Test
    void aChangeBetweenTheReadAndTheFirstLookStillShows() throws IOException {
        final Path file = Files.writeString(dir.resolve("INDEX.md"), "# one");
        show(new ViewState(ID, "INDEX.md", FileView.read(file, 0).spec(), Placement.SIDE, false, "", 0));
        replace(file, "# two");

        look(2);

        assertThat(shown()).isEqualTo(new ViewSpec.Markdown("# two", file.toString()));
        look(4);
        assertThat(reloads).hasSize(1);
    }

    /// A reload the reducer has not applied yet when the file is written again: once applied, the newest write shows.
    @Test
    void aWriteWhileAReloadWaitsToBeAppliedStillShows() throws IOException {
        final Path file = Files.writeString(dir.resolve("INDEX.md"), "# one");
        show(new ViewState(ID, "INDEX.md", FileView.read(file, 0).spec(), Placement.SIDE, false, "", 0));
        look(2);

        replace(file, "# two");
        lagging(2);
        assertThat(queued).as("the reload waits for the reducer").hasSize(1);
        replace(file, "# three, longer");
        lagging(1);
        drain();
        look(4);

        assertThat(shown()).isEqualTo(new ViewSpec.Markdown("# three, longer", file.toString()));
    }

    /// A log caught holding a byte that is no UTF-8 keeps the text its view shows, through many looks; written as text
    /// again, the view shows it.
    @Test
    void aFileThatBrieflyReadsAsBinaryKeepsItsViewAndIsStillFollowed() throws IOException {
        final Path file = Files.writeString(dir.resolve("run.log"), "line one");
        final ViewSpec before = FileView.read(file, 0).spec();
        show(new ViewState(ID, "run.log", before, Placement.SIDE, false, "", 0));
        look(2);

        Files.write(file, new byte[] {'l', 'i', 'n', 'e', ' ', (byte) 0xC3, '('});
        look(5);
        assertThat(reloads).isEmpty();
        assertThat(shown()).isEqualTo(before);

        Files.writeString(file, "line two");
        look(3);
        assertThat(shown()).isEqualTo(new ViewSpec.Text(file.toString(), "line two", "log", 0, true, true));
    }

    /// A log appended before every look never holds still, and its view still shows it by the third look, with what
    /// the file held at that look.
    @Test
    void aFileThatNeverHoldsStillReloadsWithinTheMostLooks() throws IOException {
        final Path file = Files.writeString(dir.resolve("build.log"), "line 0\n");
        show(new ViewState(ID, "build.log", FileView.read(file, 0).spec(), Placement.SIDE, false, "", 0));
        look(1);

        final StringBuilder written = new StringBuilder("line 0\n");
        for (int i = 1; i <= FileViewReloads.MOST_LOOKS; i++) {
            written.append("line ").append(i).append('\n');
            Files.writeString(file, written);
            look(1);
        }

        assertThat(reloads).hasSize(1);
        assertThat(shown()).isEqualTo(new ViewSpec.Text(file.toString(), written.toString(), "log", 0, true, true));
    }

    /// Started, a look that fails with an unchecked exception is not the last: the next one still comes.
    @Test
    void aLookThatFailsIsNotTheLast() throws InterruptedException {
        final CountDownLatch looked = new CountDownLatch(3);
        try (final FileViewReloads failing = new FileViewReloads(this::apply, () -> {
            looked.countDown();
            throw new IllegalStateException("no state");
        })) {
            failing.start();
            assertThat(looked.await(10, TimeUnit.SECONDS)).as("three looks, each failing").isTrue();
        }
    }

    private static void replace(final Path file, final String text) throws IOException {
        final Path next = Files.writeString(file.resolveSibling(file.getFileName() + ".tmp"), text);
        Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private void apply(final Intent intent) {
        reloads.add((Intent.ReloadView) intent);
        queued.add(intent);
    }

    private void drain() {
        for (final Intent intent : queued) {
            state = reducer.apply(state, intent).state();
        }
        queued.clear();
    }

    private void show(final ViewState view) {
        state = state.withViews(List.of(view));
    }

    private ViewSpec shown() {
        return state.view(ID).orElseThrow().spec();
    }

    /// Looks `times` times, the reducer applying what each look dispatched before the next.
    private void look(final int times) {
        for (int i = 0; i < times; i++) {
            looks.tick();
            drain();
        }
    }

    /// Looks `times` times while the reducer applies nothing.
    private void lagging(final int times) {
        for (int i = 0; i < times; i++) {
            looks.tick();
        }
    }
}
