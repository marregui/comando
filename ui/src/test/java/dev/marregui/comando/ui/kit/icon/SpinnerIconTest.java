package dev.marregui.comando.ui.kit.icon;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.NamedTheme;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;

import static org.assertj.core.api.Assertions.assertThat;

/// [SpinnerIcon] draws an eight-bar busy wheel in the theme's tint.
/// - Each step turns the wheel one bar clockwise, and eight steps come round.
/// - Every step paints inside the icon's square and differs from the last.
/// - The head is the tint's body and the tail fades toward the ground in every named theme.
/// - The hourglass SVG uses the gold the tint replaces.
/// - The frames are drawn once per screen scale and theme and painted from then on, pixel for pixel as the bars
///   filled directly; at most [SpinnerIcon#KEPT_SCALES] scales are kept, and another theme lets them go.
class SpinnerIconTest {

    /// [SpinnerIcon#advance] turns the head one bar clockwise (its bar index one lower), and eight advances return it
    /// to the start.
    @Test
    void theWheelTurnsOneBarPerStepAndComesRound() {
        final SpinnerIcon icon = new SpinnerIcon(16);
        final int start = icon.head();
        icon.advance();
        assertThat(icon.head()).isEqualTo(start - 1);
        for (int i = 1; i < 8; i++) {
            icon.advance();
        }
        assertThat(icon.head()).as("eight steps make one revolution").isEqualTo(start);
    }

    /// A 16 px icon painted at offset 4 in a 24 px image changes between steps and leaves every pixel outside its
    /// square transparent.
    @Test
    void everyStepPaintsInsideTheIconAndDiffersFromTheLast() {
        final SpinnerIcon icon = new SpinnerIcon(16);
        assertThat(icon.getIconWidth()).isEqualTo(16);
        assertThat(icon.getIconHeight()).isEqualTo(16);
        final BufferedImage before = paint(icon);
        icon.advance();
        final BufferedImage after = paint(icon);
        assertThat(pixels(after)).isNotEqualTo(pixels(before));
        // nothing is drawn outside the 16x16 square at the offset
        for (int x = 0; x < 24; x++) {
            for (int y = 0; y < 24; y++) {
                final boolean inside = x >= 4 && x < 20 && y >= 4 && y < 20;
                if (!inside) {
                    assertThat(after.getRGB(x, y) >>> 24).as("alpha at " + x + "," + y).isZero();
                }
            }
        }
    }

    /// For each [NamedTheme], bar 0 is the tint's body and is painted, bar 7 is nearer the ground colour than bar 0,
    /// and no bar is a saturated blue (full blue, red under `0x40`).
    @Test
    void theHeadIsTheTintChosenAndTheTailFadesIntoTheGroundInEveryTheme() throws Exception {
        try {
            final SpinnerIcon icon = new SpinnerIcon(32);
            for (final NamedTheme t : NamedTheme.values()) {
                Theme.ground(t.ground);
                Theme.tint(t.tint);
                assertThat(Theme.spinnerShade(0)).as("the head in " + t).isEqualTo(t.tint.body);
                assertThat(distance(Theme.spinnerShade(7), t.ground.color))
                        .as("the tail nearer the ground than the head, in " + t)
                        .isLessThan(distance(Theme.spinnerShade(0), t.ground.color));
                final BufferedImage img = new BufferedImage(40, 40, BufferedImage.TYPE_INT_ARGB);
                final Graphics2D g = img.createGraphics();
                icon.paintIcon(null, g, 4, 4);
                g.dispose();
                assertThat(count(img, t.tint.body)).as("the head painted in " + t).isPositive();
                assertThat(IntStream.range(0, 8).mapToObj(Theme::spinnerShade)
                        .filter(c -> c.getBlue() == 0xFF && c.getRed() < 0x40))
                        .as("no bar in the old blue, in " + t).isEmpty();
            }
        } finally {
            Theme.ground(Ground.GRAPHITE);
            Theme.tint(Tint.TREASURE);
        }
    }

    /// `hourglass.svg` holds [Icons#SVG_GOLD] and not the blue `#548AF7`, so [Icons#gilded] repaints it in the tint.
    @Test
    void theHourglassIsDrawnInTheSvgsGoldSoItPaintsInTheTint() throws Exception {
        final String svg = Files.readString(Path.of("src/main/resources/icons/hourglass.svg"));
        assertThat(svg).contains(String.format("#%06X", Icons.SVG_GOLD)).doesNotContain("#548AF7");
    }

    /// At screen scales 1 and 2, every step's paint from the kept frames matches, pixel for pixel, the bars filled
    /// directly at the same offset and scale, on a clear image and on the ground.
    @Test
    void theKeptFramesPaintTheSamePixelsAsTheBarsFilledDirectly() {
        for (final int scale : new int[] {1, 2}) {
            for (final boolean onGround : new boolean[] {false, true}) {
                final SpinnerIcon icon = new SpinnerIcon(16);
                for (int step = 0; step < 8; step++) {
                    final BufferedImage cached = canvas(scale, onGround);
                    final Graphics2D g = cached.createGraphics();
                    g.scale(scale, scale);
                    icon.paintIcon(null, g, 4, 4);
                    g.dispose();
                    final BufferedImage direct = canvas(scale, onGround);
                    final Graphics2D d = direct.createGraphics();
                    d.scale(scale, scale);
                    d.translate(4, 4);
                    d.clipRect(0, 0, 16, 16);
                    SpinnerIcon.paintBars(d, SpinnerIcon.bars(16), icon.head());
                    d.dispose();
                    assertThat(pixels(cached))
                            .as("step " + step + " at scale " + scale + (onGround ? " on the ground" : ""))
                            .isEqualTo(pixels(direct));
                    icon.advance();
                }
                assertThat(icon.drawnSets()).as("one set of frames at scale " + scale).isEqualTo(1);
            }
        }
    }

    /// Sixteen steps painted at one scale draw the frames once: every later paint copies a kept frame.
    @Test
    void aTurnDrawsItsFramesOnceAndEveryLaterStepCopiesThem() {
        final SpinnerIcon icon = new SpinnerIcon(16);
        for (int step = 0; step < 16; step++) {
            paint(icon);
            icon.advance();
        }
        assertThat(icon.drawnSets()).isEqualTo(1);
        assertThat(icon.keptScales()).isEqualTo(1);
    }

    /// Painted at five scales, the icon keeps frames for [SpinnerIcon#KEPT_SCALES] of them, the ones painted last:
    /// the last scale paints again without drawing, the first is drawn anew.
    @Test
    void theKeptFramesStayWithinTheirBoundAndKeepThoseLastPainted() {
        final SpinnerIcon icon = new SpinnerIcon(16);
        final double[] scales = {1, 1.25, 1.5, 2, 3};
        for (final double s : scales) {
            paintAt(icon, s);
        }
        assertThat(icon.keptScales()).isEqualTo(SpinnerIcon.KEPT_SCALES);
        assertThat(icon.drawnSets()).isEqualTo(scales.length);
        paintAt(icon, 3);
        assertThat(icon.drawnSets()).as("the scale painted last is kept").isEqualTo(scales.length);
        paintAt(icon, 1);
        assertThat(icon.drawnSets()).as("the scale painted first was let go").isEqualTo(scales.length + 1);
        assertThat(icon.keptScales()).isEqualTo(SpinnerIcon.KEPT_SCALES);
    }

    /// Another tint lets go of the frames kept at every scale, and the next paint draws the head in the new tint.
    @Test
    void anotherThemeLetsTheKeptFramesGo() {
        try {
            Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
            final SpinnerIcon icon = new SpinnerIcon(32);
            paintAt(icon, 1);
            paintAt(icon, 2);
            assertThat(icon.keptScales()).isEqualTo(2);
            final Tint other = Arrays.stream(Tint.values()).filter(t -> t != Tint.TREASURE).findFirst().orElseThrow();
            Theme.tint(other);
            final BufferedImage img = new BufferedImage(40, 40, BufferedImage.TYPE_INT_ARGB);
            final Graphics2D g = img.createGraphics();
            icon.paintIcon(null, g, 4, 4);
            g.dispose();
            assertThat(icon.keptScales()).isEqualTo(1);
            assertThat(icon.drawnSets()).isEqualTo(3);
            assertThat(count(img, other.body)).as("the head painted in " + other).isPositive();
        } finally {
            Theme.ground(Ground.GRAPHITE);
            Theme.tint(Tint.TREASURE);
        }
    }

    private static BufferedImage canvas(final int scale, final boolean onGround) {
        final BufferedImage img = new BufferedImage(24 * scale, 24 * scale, BufferedImage.TYPE_INT_ARGB);
        if (onGround) {
            final Graphics2D g = img.createGraphics();
            g.setColor(Theme.ground());
            g.fillRect(0, 0, img.getWidth(), img.getHeight());
            g.dispose();
        }
        return img;
    }

    private static void paintAt(final SpinnerIcon icon, final double scale) {
        final BufferedImage img = new BufferedImage(80, 80, BufferedImage.TYPE_INT_ARGB);
        final Graphics2D g = img.createGraphics();
        g.scale(scale, scale);
        icon.paintIcon(null, g, 4, 4);
        g.dispose();
    }

    private static int distance(final Color a, final Color b) {
        final int r = a.getRed() - b.getRed();
        final int g = a.getGreen() - b.getGreen();
        final int bl = a.getBlue() - b.getBlue();
        return r * r + g * g + bl * bl;
    }

    private static int count(final BufferedImage img, final Color c) {
        int n = 0;
        for (final int p : pixels(img)) {
            if ((p >>> 24) == 0xFF && (p & 0xFFFFFF) == (c.getRGB() & 0xFFFFFF)) {
                n++;
            }
        }
        return n;
    }

    private static BufferedImage paint(final SpinnerIcon icon) {
        final BufferedImage img = new BufferedImage(24, 24, BufferedImage.TYPE_INT_ARGB);
        final Graphics2D g = img.createGraphics();
        icon.paintIcon(null, g, 4, 4);
        g.dispose();
        return img;
    }

    private static int[] pixels(final BufferedImage img) {
        return img.getRGB(0, 0, img.getWidth(), img.getHeight(), null, 0, img.getWidth());
    }
}
