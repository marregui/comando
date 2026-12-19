package dev.marregui.comando.ui.widgets.transcript;

import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.RepaintManager;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.marregui.comando.core.state.BackgroundTask;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.ui.contract.WidgetContext;
import dev.marregui.comando.ui.kit.action.ActionRegistry;
import dev.marregui.comando.ui.kit.async.OnEdt;
import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.NamedTheme;
import dev.marregui.comando.ui.kit.theme.Style;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;
import dev.marregui.comando.ui.widgets.transcript.render.TranscriptCanvas.RunningAgent;

import static org.assertj.core.api.Assertions.assertThat;

/// [AgentStrip] names every running sub-agent on one line; showing it keeps the transcript's end in view.
/// - chips that do not fit on the line are counted in a last chip
/// - a chip is square, in the regions' hairline, under a console theme, and round under a plain one
@ExtendWith(OnEdt.class)
class AgentStripTest {

    @BeforeAll
    static void headless() {
        System.setProperty("java.awt.headless", "true");
    }

    private static void layoutTree(final Component c) {
        if (c instanceof Container k) {
            k.doLayout();
            for (final Component child : k.getComponents()) {
                layoutTree(child);
            }
        }
    }

    private static Block.ToolCall agent(final String id, final String description) {
        return new Block.ToolCall(id, "Agent", "{\"description\":\"" + description + "\",\"prompt\":\"Do it.\"}", "",
                Block.ToolStatus.RUNNING, "");
    }

    /// Four running calls and two background tasks make six chips; at 1 200 px three to five fit on one line and the
    /// rest are counted as `+N`; at 2 400 px all fit and the count is empty.
    @Test
    void chipsThatDoNotFitOnTheLineAreCountedInALastChip() {
        final TranscriptWidget widget = new TranscriptWidget(new WidgetContext(intent -> { }, new ActionRegistry()));
        final Transcript t = new Transcript();
        t.append(new Block.UserPrompt("review", "main", ""));
        t.append(agent("a1", "Check the adapter's tail"));
        t.append(agent("a2", "Check the UI side's strip"));
        t.append(agent("a3", "Verify the transcript gate"));
        t.append(agent("a4", "Probe the file parser inputs"));
        widget.render(new TranscriptView("s", t));
        final long started = System.currentTimeMillis() - 724_000L; // 12 min 04 s ago
        widget.setBackgroundTasks(List.of(
                new BackgroundTask("t1", "local_agent", "Watch the build and report", started),
                new BackgroundTask("t2", "local_agent", "Summarise the review findings", started)));

        final Component root = widget.component();
        root.setSize(1200, 600);
        layoutTree(root);

        final AgentStrip strip = widget.strip();
        assertThat(strip.chips()).hasSize(6);
        final List<JLabel> shown = strip.shownChips();
        for (final JLabel chip : shown) {
            assertThat(chip.getY() + chip.getHeight()).as("on the strip's one line").isLessThanOrEqualTo(strip.getHeight());
            assertThat(chip.getX() + chip.getWidth()).isLessThanOrEqualTo(strip.getWidth());
        }
        assertThat(shown.size()).as("most fit at 1 200 px").isBetween(3, 5);
        assertThat(strip.moreText()).isEqualTo("+" + (6 - shown.size()));

        root.setSize(2400, 600);
        layoutTree(root);
        assertThat(strip.shownChips()).as("all fit when there is room").hasSize(6);
        assertThat(strip.moreText()).isEmpty();
    }

    /// A chip's corner pixel: left clear by the round fill under a plain theme; under a console theme the hairline of a
    /// square chip, with the card's fill just inside it.
    @Test
    void aChipIsSquareUnderAConsoleThemeAndRoundUnderAPlainOne() {
        final AgentStrip strip = new AgentStrip(_ -> { }, _ -> { }, () -> 0L);
        strip.show(List.of(), List.of(new BackgroundTask("t1", AgentStrip.LOCAL_AGENT, "Watch the build", 1_000L)));
        final JLabel chip = strip.chips().getFirst();
        chip.setSize(120, 20);
        assertThat(Theme.style()).isEqualTo(Style.PLAIN);
        assertThat(painted(chip).getRGB(0, 0)).as("plain: the corner left clear").isZero();
        final Ground ground = Theme.groundChosen();
        final Tint tint = Theme.tint();
        Theme.choose(NamedTheme.CONSOLE_AMBER.ground, NamedTheme.CONSOLE_AMBER.tint);
        try {
            final BufferedImage image = painted(chip);
            assertThat(image.getRGB(0, 0)).as("console: the hairline's corner").isEqualTo(Theme.CARD_BORDER.getRGB());
            assertThat(image.getRGB(119, 19)).as("console: the far corner").isEqualTo(Theme.CARD_BORDER.getRGB());
            assertThat(image.getRGB(1, 1)).as("console: the fill").isEqualTo(Theme.CARD.getRGB());
        } finally {
            Theme.choose(ground, tint);
        }
    }

    /// A tick repaints a running chip's spinner only: the region it asks to repaint is the icon's square, not the chip
    /// with its text.
    @Test
    void aTickRepaintsOnlyTheSpinner() {
        final AgentStrip strip = new AgentStrip(_ -> { }, _ -> { }, () -> 0L);
        strip.show(List.of(new RunningAgent("a1", "Check the adapter's tail", 1_000L, "")), List.of());
        final JLabel chip = strip.chips().getFirst();
        chip.setSize(chip.getPreferredSize());
        final List<Rectangle> asked = new ArrayList<>();
        final RepaintManager before = RepaintManager.currentManager(chip);
        RepaintManager.setCurrentManager(new RepaintManager() {
            @Override
            public void addDirtyRegion(final JComponent c, final int x, final int y, final int w, final int h) {
                if (c == chip) {
                    asked.add(new Rectangle(x, y, w, h));
                }
            }
        });
        try {
            strip.tick();
        } finally {
            RepaintManager.setCurrentManager(before);
        }
        assertThat(asked).hasSize(1);
        assertThat(asked.getFirst().width).as("the icon's width").isEqualTo(chip.getIcon().getIconWidth());
        assertThat(asked.getFirst().width).as("not the whole chip").isLessThan(chip.getWidth() / 2);
    }

    private static BufferedImage painted(final JLabel chip) {
        final BufferedImage image = new BufferedImage(chip.getWidth(), chip.getHeight(), BufferedImage.TYPE_INT_ARGB);
        final Graphics2D g = image.createGraphics();
        try {
            chip.paint(g);
        } finally {
            g.dispose();
        }
        return image;
    }

}
