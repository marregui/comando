package dev.marregui.comando.app;

import java.awt.Container;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.swing.JFrame;
import javax.swing.JTabbedPane;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import dev.marregui.comando.core.console.ConsoleRegistry;
import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.effect.EffectRouter;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.port.Clock;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.ViewState;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.testkit.Await;
import dev.marregui.comando.testkit.RecordingPorts;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.shell.ComandoUi;
import dev.marregui.comando.ui.shell.Setup;

import static dev.marregui.comando.testkit.Swing.collect;
import static dev.marregui.comando.testkit.Swing.frame;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// Replays recorded intent logs against the real Swing shell, with every adapter replaced by a recording fake. Needs a
/// display: run with `./gradlew :app:uiTest` (on Linux under `xvfb-run`).
/// - the window shows what the replayed log's final state says
@EnabledIfSystemProperty(named = "comando.uiTests", matches = "true")
class UiReplayTest {

    /// After the replay the window title names the focused panel, the workspace tabs are the state's panels with the
    /// focused one selected, the lower tabs hold Session, Approvals, Terminal, Results and the lower views with the
    /// state's lower tab selected, and the side pane shows exactly the side views, wider than a fifth of the window.
    @Test
    void snapshotSessionRendersItsFinalState() throws Exception {
        final IntentLog.Replay replay =
                IntentLog.read(Path.of(getClass().getResource("/replay/snapshot.jsonl").toURI()));
        final RecordingPorts ports = new RecordingPorts();
        final Deferred effects = new Deferred();
        try (final StateLoop loop = replay.loop(Clock.SYSTEM, effects)) {
            final ComandoUi ui = new ComandoUi(new ComandoUi.Dependencies(loop, loop::state, loop,
                    new TranscriptRegistry(), new ResultRegistry(),
                    new ConsoleRegistry(), new SchemaRegistry(), new Texts(), List::of, null, Setup.NONE,
                    "replay", null, null, () -> { }));
            effects.target = new EffectRouter(ports, ports, ports, ui, ports, ports);
            try (ui) {
                final Settled settled = new Settled(loop);
                loop.addObserver(settled);
                loop.start();
                ui.start(ComandoUi.Options.NONE);
                for (final Intent i : replay.intents()) {
                    loop.dispatch(i);
                }
                final AppState end = settled.end();
                // the window shows the settled state once the render it posted has run: wait for it, bounded
                await().atMost(Duration.ofSeconds(10)).ignoreExceptions()
                        .untilAsserted(() -> SwingUtilities.invokeAndWait(() -> check(end)));
                shoot(Path.of("build/reports/replay/snapshot.png"));
            }
        }
    }

    private static void check(final AppState s) {
        final JFrame frame = frame();
        assertThat(frame).as("the window").isNotNull();
        assertThat(frame.getTitle()).as("the instance's name alone").isEqualTo("comando");
        final JTabbedPane workspace = tabs(frame, "workspace");
        assertThat(titles(workspace)).containsExactlyElementsOf(s.panels().stream().map(p -> p.title()).toList());
        assertThat(workspace.getTitleAt(workspace.getSelectedIndex())).isEqualTo(s.focusedPanel().title());
        assertThat(workspace.isShowing()).isTrue();
        assertThat(workspace.getWidth()).as("editor width").isGreaterThan(frame.getWidth() / 5);

        final JTabbedPane lower = tabs(frame, "lower");
        final List<String> lowerViews = s.views().stream().filter(v -> v.placement() == Placement.LOWER)
                .map(ViewState::title).toList();
        assertThat(titles(lower)).containsSubsequence("Session", "Approvals", "Terminal", "Results")
                .containsAll(lowerViews);
        final String approvals = s.approvals().isEmpty() ? "Approvals" : "Approvals (" + s.approvals().size() + ")";
        assertThat(titles(lower)).contains(approvals);
        final String selected = lower.getTitleAt(lower.getSelectedIndex());
        switch (s.lowerTab().kind()) {
            case RESULTS -> assertThat(selected).isEqualTo("Results");
            case SESSION -> assertThat(selected).isEqualTo("Session");
            case APPROVALS -> assertThat(selected).startsWith("Approvals");
            case TERMINAL -> assertThat(selected).isEqualTo("Terminal");
            case VIEW -> assertThat(selected).isEqualTo(s.view(s.lowerTab().viewId()).orElseThrow().title());
        }
        final List<String> sideViews = s.views().stream().filter(v -> v.placement() == Placement.SIDE)
                .map(ViewState::title).toList();
        final JTabbedPane side = tabs(frame, "side");
        assertThat(titles(side)).containsExactlyInAnyOrderElementsOf(sideViews);
        assertThat(side.isShowing()).isEqualTo(!sideViews.isEmpty());
        if (!sideViews.isEmpty()) {
            assertThat(side.getWidth()).as("side pane width").isGreaterThan(frame.getWidth() / 5);
        }
        assertThat(s.lowerTab()).isNotNull().isNotEqualTo(new LowerTab(LowerTab.Kind.VIEW, -1));
    }

    private static JTabbedPane tabs(final Container root, final String name) {
        final List<JTabbedPane> found = new ArrayList<>();
        collect(root, JTabbedPane.class, t -> name.equals(t.getName()), found);
        assertThat(found).as("tab pane " + name).hasSize(1);
        return found.getFirst();
    }

    private static List<String> titles(final JTabbedPane t) {
        final List<String> out = new ArrayList<>();
        for (int i = 0; i < t.getTabCount(); i++) {
            out.add(t.getTitleAt(i));
        }
        return out;
    }

    private static void shoot(final Path file) throws Exception {
        Files.createDirectories(file.getParent());
        SwingUtilities.invokeAndWait(() -> {
            final JFrame f = frame();
            final BufferedImage img = new BufferedImage(f.getRootPane().getWidth(), f.getRootPane().getHeight(),
                    BufferedImage.TYPE_INT_RGB);
            final Graphics2D g = img.createGraphics();
            f.getRootPane().paint(g);
            g.dispose();
            try {
                ImageIO.write(img, "png", file.toFile());
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private static final class Texts implements PanelTexts {
        private final Map<String, String> map = new ConcurrentHashMap<>();

        @Override
        public String load(final PanelId panel) {
            return map.getOrDefault(panel.value(), "");
        }

        @Override
        public void changed(final PanelId panel, final String text) {
            map.put(panel.value(), text);
        }

        @Override
        public void forget(final PanelId panel) {
            map.remove(panel.value());
        }
    }

    /**
     * Tells when the loop has applied all it was given, however long each intent takes: the loop applies intents in the
     * order they were queued, so a marker it reaches right after the marker before it had no intent between them.
     */
    private static final class Settled implements StateLoop.IntentObserver {
        /** Names a panel no state has, so it changes nothing; told from the replay's intents by identity. */
        private static final Intent MARKER = new Intent.FocusPanel(new PanelId("no such panel"));

        private final StateLoop loop;
        /** What the loop had applied as it reached each marker. */
        private final BlockingQueue<Reached> reached = new LinkedBlockingQueue<>();
        /** The intents applied so far, markers aside. The loop's thread only. */
        private long applied;

        private Settled(final StateLoop loop) {
            this.loop = loop;
        }

        @Override
        public void observe(final Intent intent) {
            if (intent == MARKER) {
                reached.add(new Reached(applied, loop.state()));
            } else {
                applied++;
            }
        }

        /**
         * The state once nothing was applied between two markers, the event thread having run what it held between
         * them, so what the shell dispatched in answer is applied too. Fails when 20 s pass first.
         */
        AppState end() throws Exception {
            final long deadlineNanos = System.nanoTime() + Await.LIMIT.toNanos();
            Reached before = mark(deadlineNanos);
            while (true) {
                SwingUtilities.invokeAndWait(() -> { });
                final Reached now = mark(deadlineNanos);
                if (now.applied() == before.applied()) {
                    return now.state();
                }
                before = now;
            }
        }

        private Reached mark(final long deadlineNanos) throws InterruptedException {
            loop.dispatch(MARKER);
            final Reached now = reached.poll(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
            assertThat(now).as("the loop at the marker in time").isNotNull();
            return now;
        }

        /** The loop at a marker: how many intents it had applied, and the state they left. */
        private record Reached(long applied, AppState state) {
        }
    }

    /** Effects go to the router once the shell exists, as in the app. */
    private static final class Deferred implements StateLoop.EffectHandler {
        /** Written by the test's thread once the shell exists; read by the loop's thread. */
        volatile StateLoop.EffectHandler target;

        @Override
        public void handle(final Effect effect) {
            if (target != null) {
                target.handle(effect);
            }
        }
    }
}
