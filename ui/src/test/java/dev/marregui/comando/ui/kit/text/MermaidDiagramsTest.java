package dev.marregui.comando.ui.kit.text;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.ui.kit.format.Versions;

import static org.assertj.core.api.Assertions.assertThat;

/// [MermaidDiagrams] draws Mermaid text to cached PNGs with `mmdc`, off the EDT, one drawing at a time.
/// - A diagram is drawn once, then shown from the cache at half its pixels, with no temporary files left.
/// - The same callback handed in again while drawing runs once.
/// - A rejection is remembered as unavailable with its reason, not retried.
/// - An unreadable picture, a timeout or a failed write is unavailable with its reason for a while, then tried again.
/// - A timed-out `mmdc` is stopped with the processes it started.
/// - Without `mmdc` the reason says how to install it; Mermaid's dark theme is asked for on a dark theme, its default
///   on a light one.
/// - The cache key ignores surrounding blank lines; the preview fits the pane or shows the source under a note.
class MermaidDiagramsTest {

    private static final String FLOW = "flowchart LR\n    A --> B\n";

    @TempDir
    Path dir;

    /// The first ask is pending and calls back when drawn; the second is ready at the cached path with half the 400×120
    /// picture's size, `mmdc` ran once, and the cache holds only the PNG.
    @Test
    void aDiagramIsDrawnOnceThenShownFromTheCacheAtHalfItsPixels() throws Exception {
        final MermaidDiagrams diagrams = new MermaidDiagrams(dir.resolve("cache"), fakeMmdc(false));
        try {
            final CountDownLatch drawn = new CountDownLatch(1);
            assertThat(diagrams.diagram(FLOW, drawn::countDown)).isInstanceOf(MermaidDiagrams.Diagram.Pending.class);
            assertThat(drawn.await(10, TimeUnit.SECONDS)).as("the asker hears when it is drawn").isTrue();

            final MermaidDiagrams.Diagram again = diagrams.diagram(FLOW, () -> { });
            assertThat(again).isEqualTo(new MermaidDiagrams.Diagram.Ready(
                    dir.resolve("cache").resolve(MermaidDiagrams.key(FLOW) + ".png"), 200, 60));
            assertThat(runs()).as("drawn once").isEqualTo(1);
            try (final var files = Files.list(dir.resolve("cache"))) {
                assertThat(files.map(p -> p.getFileName().toString())).as("no temporary files left")
                        .containsExactly(MermaidDiagrams.key(FLOW) + ".png");
            }
        } finally {
            diagrams.close();
        }
    }

    /// Three asks with one callback while the script waits at a gate stay pending; once a second diagram queued behind
    /// it calls back, the shared callback has run exactly once.
    @Test
    void theSameCallbackHandedInAgainWhileTheDiagramIsDrawnRunsOnce() throws Exception {
        final Path picture = dir.resolve("picture.png");
        ImageIO.write(new BufferedImage(400, 120, BufferedImage.TYPE_INT_ARGB), "png", picture.toFile());
        final Path gate = dir.resolve("gate");
        final MermaidDiagrams diagrams = new MermaidDiagrams(dir.resolve("cache"), script("""
                out=""
                while [ $# -gt 0 ]; do
                  if [ "$1" = "-o" ]; then out="$2"; fi
                  shift
                done
                while [ ! -f '%s' ]; do sleep 0.02; done
                cp '%s' "$out"
                """.formatted(gate, picture)));
        try {
            final AtomicInteger told = new AtomicInteger();
            final Runnable preview = told::incrementAndGet;
            for (int i = 0; i < 3; i++) {
                assertThat(diagrams.diagram(FLOW, preview)).as("held at the gate")
                        .isInstanceOf(MermaidDiagrams.Diagram.Pending.class);
            }
            final CountDownLatch other = new CountDownLatch(1);
            diagrams.diagram("flowchart LR\n    X --> Y\n", other::countDown);
            Files.createFile(gate);
            // one drawing at a time: once the next is heard, every callback of the first has run
            assertThat(other.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(told).hasValue(1);
        } finally {
            diagrams.close();
        }
    }

    /// A script that exits 1 with a parse error yields unavailable with `mmdc cannot draw it:` and the stderr line, and
    /// a second ask runs no second process.
    @Test
    void aDiagramMmdcRejectsSaysWhyAndIsNotDrawnAgain() throws Exception {
        final MermaidDiagrams diagrams = new MermaidDiagrams(dir.resolve("cache"), fakeMmdc(true));
        try {
            final CountDownLatch done = new CountDownLatch(1);
            diagrams.diagram("flowchart LR\n  A -->", done::countDown);
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(diagrams.diagram("flowchart LR\n  A -->", () -> { }))
                    .isEqualTo(new MermaidDiagrams.Diagram.Unavailable(
                            "mmdc cannot draw it: Error: Parse error on line 2:"));
            assertThat(runs()).isEqualTo(1);
        } finally {
            diagrams.close();
        }
    }

    /// `mmdc` is called with `-t dark` for a dark theme and `-t default` for a light one, whose lines show on a pale
    /// ground; the two pictures are kept apart, so the same text is drawn once per mode.
    @Test
    void aDiagramIsDrawnInMermaidsDarkThemeOnADarkThemeAndItsDefaultOnALightOne() throws Exception {
        final Path picture = dir.resolve("picture.png");
        ImageIO.write(new BufferedImage(400, 120, BufferedImage.TYPE_INT_ARGB), "png", picture.toFile());
        final MermaidDiagrams diagrams = new MermaidDiagrams(dir.resolve("cache"), script("""
                out=""
                while [ $# -gt 0 ]; do
                  if [ "$1" = "-o" ]; then out="$2"; fi
                  if [ "$1" = "-t" ]; then echo "$2" >> '%s'; fi
                  shift
                done
                cp '%s' "$out"
                """.formatted(dir.resolve("themes"), picture)));
        try {
            final CountDownLatch dark = new CountDownLatch(1);
            diagrams.diagram(FLOW, false, dark::countDown);
            assertThat(dark.await(10, TimeUnit.SECONDS)).isTrue();
            final CountDownLatch light = new CountDownLatch(1);
            assertThat(diagrams.diagram(FLOW, true, light::countDown)).as("not the dark picture")
                    .isInstanceOf(MermaidDiagrams.Diagram.Pending.class);
            assertThat(light.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(Files.readAllLines(dir.resolve("themes"))).containsExactly("dark", "default");
            assertThat(diagrams.diagram(FLOW, false, () -> { })).isInstanceOf(MermaidDiagrams.Diagram.Ready.class);
            assertThat(diagrams.diagram(FLOW, true, () -> { })).isInstanceOf(MermaidDiagrams.Diagram.Ready.class);
            assertThat(MermaidDiagrams.key(FLOW, true)).isNotEqualTo(MermaidDiagrams.key(FLOW, false));
        } finally {
            diagrams.close();
        }
    }

    /// When `mmdc` writes something that is not a PNG, the re-ask from the ready callback is unavailable, the caller is
    /// told once with no drawing queued after it, and the unreadable file is removed.
    @Test
    void aPictureThatCannotBeReadIsShownAsAFailureNotAnnouncedAgainAndAgain() throws Exception {
        final MermaidDiagrams diagrams = new MermaidDiagrams(dir.resolve("cache"), script("""
                out=""
                while [ $# -gt 0 ]; do
                  if [ "$1" = "-o" ]; then out="$2"; fi
                  shift
                done
                printf 'not a png' > "$out"
                """));
        try {
            final AtomicInteger told = new AtomicInteger();
            final AtomicReference<MermaidDiagrams.Diagram> afterReady = new AtomicReference<>();
            final CountDownLatch ready = new CountDownLatch(1);
            // as the preview does: told it is ready, it asks again
            final Runnable redraw = () -> {
                told.incrementAndGet();
                afterReady.set(diagrams.diagram(FLOW, () -> told.incrementAndGet()));
                ready.countDown();
            };
            assertThat(diagrams.diagram(FLOW, redraw)).isInstanceOf(MermaidDiagrams.Diagram.Pending.class);
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(afterReady.get())
                    .isEqualTo(new MermaidDiagrams.Diagram.Unavailable("mmdc drew a picture that cannot be read"));
            assertThat(diagrams.diagram(FLOW, () -> told.incrementAndGet()))
                    .isInstanceOf(MermaidDiagrams.Diagram.Unavailable.class);
            assertThat(told).as("told once; no drawing queued after it").hasValue(1);
            assertThat(dir.resolve("cache").resolve(MermaidDiagrams.key(FLOW) + ".png"))
                    .as("the unreadable picture is removed").doesNotExist();
        } finally {
            diagrams.close();
        }
    }

    /// A script that outlives the 500 ms bound yields unavailable `mmdc did not finish within…`, and the child it
    /// started is no longer alive.
    @Test
    void mmdcThatDoesNotFinishIsStoppedWithWhatItStarted() throws Exception {
        final Path child = dir.resolve("child.pid");
        final MermaidDiagrams diagrams = new MermaidDiagrams(dir.resolve("cache"), script("""
                sleep 60 &
                echo $! > '%s'
                wait
                """.formatted(child)), Duration.ofMillis(500));
        try {
            final CountDownLatch done = new CountDownLatch(1);
            diagrams.diagram(FLOW, done::countDown);
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(diagrams.diagram(FLOW, () -> { }))
                    .isInstanceOfSatisfying(MermaidDiagrams.Diagram.Unavailable.class,
                    u -> assertThat(u.why()).startsWith("mmdc did not finish within"));
            final long pid = Long.parseLong(Files.readString(child).strip());
            final Optional<ProcessHandle> sleeper = ProcessHandle.of(pid);
            if (sleeper.isPresent()) {
                sleeper.get().onExit().get(5, TimeUnit.SECONDS);
            }
            assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive)).as("the process mmdc started is stopped too")
                    .isNotEqualTo(Optional.of(true));
        } finally {
            diagrams.close();
        }
    }

    /// A diagram whose first run outlives the 2 s bound is drawn again at the next ask when the failure stands no time,
    /// and the second run's picture is shown.
    @Test
    void aDiagramThatRanOutOfTimeIsDrawnAgainOnceTheFailureNoLongerStands() throws Exception {
        final Path picture = dir.resolve("picture.png");
        ImageIO.write(new BufferedImage(400, 120, BufferedImage.TYPE_INT_ARGB), "png", picture.toFile());
        final Path exe = script("""
                if [ ! -f '%1$s' ]; then touch '%1$s'; exec sleep 60; fi
                out=""
                while [ $# -gt 0 ]; do
                  if [ "$1" = "-o" ]; then out="$2"; fi
                  shift
                done
                cp '%2$s' "$out"
                """.formatted(dir.resolve("ran"), picture));
        final MermaidDiagrams diagrams =
                new MermaidDiagrams(dir.resolve("cache"), exe, Duration.ofSeconds(2), Duration.ZERO);
        try {
            assertThat(ask(diagrams)).as("asked again at once, as the failure stands no time: being drawn")
                    .isInstanceOf(MermaidDiagrams.Diagram.Pending.class);
            assertThat(ask(diagrams)).isInstanceOf(MermaidDiagrams.Diagram.Ready.class);
        } finally {
            diagrams.close();
        }
    }

    /// With a file where the cache folder should be, the diagram is unavailable, and still is when the folder can be
    /// made again: the failure stands for [MermaidDiagrams#RETRY]. Where it stands no time, the diagram is drawn.
    @Test
    void aDiagramThatCannotBeWrittenIsTriedAgainOnlyAfterAWhile() throws Exception {
        final Path exe = fakeMmdc(false);
        for (final Duration retry : List.of(MermaidDiagrams.RETRY, Duration.ZERO)) {
            final Path cache = dir.resolve("cache-" + retry);
            Files.writeString(cache, "a file, not a folder");
            final MermaidDiagrams diagrams = new MermaidDiagrams(cache, exe, MermaidDiagrams.TIMEOUT, retry);
            try {
                final CountDownLatch failed = new CountDownLatch(1);
                diagrams.diagram(FLOW, failed::countDown);
                assertThat(failed.await(10, TimeUnit.SECONDS)).isTrue();
                Files.delete(cache);
                assertThat(ask(diagrams)).as("stands for " + retry).isInstanceOf(retry.isZero()
                        ? MermaidDiagrams.Diagram.Ready.class : MermaidDiagrams.Diagram.Unavailable.class);
            } finally {
                diagrams.close();
            }
        }
    }

    /// A diagram `mmdc` rejected is unavailable for good: even where other failures stand no time, no second process
    /// runs.
    @Test
    void aRejectionStandsHoweverLongAgoItWas() throws Exception {
        final MermaidDiagrams diagrams =
                new MermaidDiagrams(dir.resolve("cache"), fakeMmdc(true), MermaidDiagrams.TIMEOUT, Duration.ZERO);
        try {
            assertThat(ask(diagrams)).isInstanceOf(MermaidDiagrams.Diagram.Unavailable.class);
            assertThat(ask(diagrams)).isInstanceOf(MermaidDiagrams.Diagram.Unavailable.class);
            assertThat(runs()).isEqualTo(1);
        } finally {
            diagrams.close();
        }
    }

    /// With no executable the diagram is unavailable at once, and the reason names the `npm install` command.
    @Test
    void withoutMmdcTheSourceShowsWithHowToGetIt() {
        final MermaidDiagrams diagrams = new MermaidDiagrams(dir.resolve("cache"), null);
        assertThat(diagrams.diagram(FLOW, () -> { })).isInstanceOfSatisfying(MermaidDiagrams.Diagram.Unavailable.class,
                u -> assertThat(u.why()).contains("npm install -g @mermaid-js/mermaid-cli"));
    }

    /// [MermaidDiagrams#key] is a 32-character key equal for the text with blank lines around it and different for
    /// other text; [Versions#compare] compares Node versions numerically.
    @Test
    void theKeyFollowsTheTextNotItsSurroundingBlankLines() {
        assertThat(MermaidDiagrams.key(FLOW)).isEqualTo(MermaidDiagrams.key("\n" + FLOW + "\n\n"))
                .isNotEqualTo(MermaidDiagrams.key("flowchart LR\n    A --> C\n")).hasSize(32);
        assertThat(Versions.compare("v22.20.0", "v20.9.1")).isPositive();
        assertThat(Versions.compare("v9.0.0", "v10.0.0")).isNegative();
    }

    /// [HtmlPane#diagramHtml] scales a ready picture to the pane's width keeping its ratio, shows a pending one's
    /// escaped source under `drawing the diagram…`; [MarkdownHtml#render] hands mermaid fences to the diagram function,
    /// or renders them as code without one.
    @Test
    void thePreviewShowsThePictureNoWiderThanThePaneElseTheSourceUnderANote() {
        final Path png = dir.resolve("d.png");
        final String ready = HtmlPane.diagramHtml(FLOW, new MermaidDiagrams.Diagram.Ready(png, 800, 100), 400);
        assertThat(ready).contains("<img src=\"" + png.toUri() + "\" width=\"400\" height=\"50\"");
        assertThat(HtmlPane.diagramHtml("A --> <b>", new MermaidDiagrams.Diagram.Pending(), 400))
                .contains("drawing the diagram…").contains("A --&gt; &lt;b&gt;").doesNotContain("<b>");
        assertThat(MarkdownHtml.render("# Plan\n\n```mermaid\n" + FLOW + "```\n",
                source -> "[diagram of " + source.strip() + "]"))
                .contains("[diagram of flowchart LR").doesNotContain("<pre");
        assertThat(MarkdownHtml.render("```mermaid\n" + FLOW + "```\n")).as("no diagram function: code")
                .contains("<pre class=\"code\"><code>flowchart LR");
    }

    /** What {@code diagrams} says of {@link #FLOW} once a drawing under way, or started by asking, has ended. */
    private static MermaidDiagrams.Diagram ask(final MermaidDiagrams diagrams) throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        final MermaidDiagrams.Diagram first = diagrams.diagram(FLOW, done::countDown);
        if (!(first instanceof MermaidDiagrams.Diagram.Pending)) {
            return first;
        }
        assertThat(done.await(20, TimeUnit.SECONDS)).as("the asker hears when the drawing ends").isTrue();
        return diagrams.diagram(FLOW, () -> { });
    }

    /**
     * A stand-in for mmdc: counts its runs, then copies a picture to the -o path, or fails as mmdc does on bad text.
     */
    private Path fakeMmdc(final boolean fails) throws Exception {
        final Path picture = dir.resolve("picture.png");
        ImageIO.write(new BufferedImage(400, 120, BufferedImage.TYPE_INT_ARGB), "png", picture.toFile());
        final Path exe = dir.resolve("bin").resolve("mmdc");
        Files.createDirectories(exe.getParent());
        Files.writeString(exe, """
                #!/bin/sh
                echo run >> '%s'
                out=""
                while [ $# -gt 0 ]; do
                  if [ "$1" = "-o" ]; then out="$2"; fi
                  shift
                done
                %s
                """.formatted(dir.resolve("runs"), fails
                ? "echo 'Error: Parse error on line 2:' >&2; exit 1"
                : "cp '" + picture + "' \"$out\""));
        exe.toFile().setExecutable(true);
        return exe;
    }

    private long runs() throws Exception {
        final Path runs = dir.resolve("runs");
        return Files.exists(runs) ? Files.readAllLines(runs).size() : 0;
    }

    /** A stand-in for mmdc that runs {@code body} as a shell script. */
    private Path script(final String body) throws Exception {
        final Path exe = dir.resolve("bin").resolve("mmdc");
        Files.createDirectories(exe.getParent());
        Files.writeString(exe, "#!/bin/sh\n" + body);
        exe.toFile().setExecutable(true);
        return exe;
    }
}
