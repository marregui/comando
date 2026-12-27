package dev.marregui.comando.ui.widgets.plot;

import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.util.List;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.view.ViewSpec;

import static org.assertj.core.api.Assertions.assertThat;

/// [PlotCanvas] prepares series for drawing and places time ticks.
/// - preparing sorts each series by x and bounds only the finite points
/// - a single point gets room around it
/// - time ticks fall on clock steps, and sub-second ranges get distinct labels
/// - a point far outside the view keeps its side of the plot
/// - a series with several points in each pixel column is drawn without gaps, each column to its extremes
/// - the crosshair is drawn over the plot's picture, which is drawn again only for another size, scale, view or data
class PlotCanvasTest {

    private static final double T0 = 1_791_800_000_000d; // 2026-10-12, a whole hour in UTC

    /// Each series is sorted by x with a NaN x last, a series sharing the x array sorts the same way, and a point
    /// without a finite x counts for no bound; one time point gets ±30 s and ±1 around it.
    @Test
    void preparingSortsEachSeriesByXAndFindsTheBoundsOfFinitePoints() {
        final double[] x = {3, 1, 2, Double.NaN};
        final PlotCanvas.Prepared p = PlotCanvas.prepare(new ViewSpec.Plot("x", "y", false, List.of(
                new ViewSpec.Series("a", x, new double[]{30, 10, 20, 99}),
                new ViewSpec.Series("b", x.clone(), new double[]{-3, -1, -2, 0}))));
        assertThat(p.series().get(0).x()).containsExactly(1, 2, 3, Double.NaN);
        assertThat(p.series().get(0).y()).containsExactly(10, 20, 30, 99);
        assertThat(p.series().get(1).y()).as("a series sharing the x is sorted the same way")
                .containsExactly(-1, -2, -3, 0);
        assertThat(List.of(p.x0(), p.x1(), p.y0(), p.y1())).as("a point without a finite x counts for no bound")
                .containsExactly(1.0, 3.0, -3.0, 30.0);
        final PlotCanvas.Prepared one =
                PlotCanvas.prepare(
                        new ViewSpec.Plot("t", "y", true,
                                List.of(new ViewSpec.Series("s", new double[]{T0}, new double[]{5}))));
        assertThat(List.of(one.x0(), one.x1(), one.y0(), one.y1())).as("one point gets room around it")
                .containsExactly(T0 - 30_000, T0 + 30_000, 4.0, 6.0);
    }

    /// Ticks over an hour starting off a step are ten minutes apart and each a whole multiple of the step.
    @Test
    void timeTicksFallOnClockSteps() {
        final double[] t = PlotCanvas.timeTicks(T0 + 1_234, T0 + 3_600_000, 8);
        assertThat(t).isNotEmpty();
        final double step = t[1] - t[0];
        assertThat(step).isEqualTo(600_000d);
        for (final double v : t) {
            assertThat(v % step).isZero();
        }
    }

    /// An 800 ms range gets 100 ms ticks whose labels differ and carry milliseconds.
    @Test
    void subSecondRangesGetDistinctLabels() {
        final double[] t = PlotCanvas.timeTicks(T0, T0 + 800, 8);
        assertThat(t[1] - t[0]).isEqualTo(100d);
        assertThat(PlotCanvas.time(t[0], 800)).isNotEqualTo(PlotCanvas.time(t[1], 800)).endsWith(".000");
    }

    /// A view zoomed to a flat stretch has its y range padded to ±1e-9, so the next point past its edge, one step up
    /// (to 7) or down (to 3), lies billions of pixels away: its pixel y stays above the plot's top or below its bottom,
    /// where an unclamped narrowing to int wraps it to the other side.
    @Test
    void aPointFarOutsideAFlatViewKeepsItsSide() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            final double[] x = {0, 1, 2, 3, 4, 5, 6, 7, 8};
            final PlotCanvas canvas = new PlotCanvas();
            canvas.setData(PlotCanvas.prepare(new ViewSpec.Plot("x", "y", false, List.of(
                    new ViewSpec.Series("up", x, new double[]{5, 5, 5, 5, 5, 5, 5, 5, 7}),
                    new ViewSpec.Series("down", x.clone(), new double[]{5, 5, 5, 5, 5, 5, 5, 5, 3})))));
            canvas.zoomTo(2, 7.5);
            final Rectangle area = new Rectangle(70, 26, 710, 432);
            assertThat(canvas.py(5, area)).as("the flat stretch is inside the plot")
                    .isBetween(area.y, area.y + area.height);
            assertThat(canvas.py(7, area)).as("a step up is above the top").isLessThan(area.y);
            assertThat(canvas.py(3, area)).as("a step down is below the bottom").isGreaterThan(area.y + area.height);
        });
    }

    /// Moving the mouse over the plot changes what is on screen, by the crosshair, and leaves the picture under it as
    /// it was drawn; a zoom, other data, another size and another screen scale each draw it again, at the screen's
    /// pixels.
    @Test
    void theCrosshairDoesNotDrawThePlotAgain() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            final PlotCanvas canvas = new PlotCanvas();
            final PlotCanvas.Prepared data = PlotCanvas.prepare(new ViewSpec.Plot("x", "y", false, List.of(
                    new ViewSpec.Series("a", new double[]{0, 1, 2, 3, 4}, new double[]{1, 3, 2, 5, 4}))));
            canvas.setData(data);
            canvas.setSize(800, 500);
            final BufferedImage still = paint(canvas, 1);
            final BufferedImage drawn = canvas.layer;
            canvas.dispatchEvent(new MouseEvent(canvas, MouseEvent.MOUSE_MOVED, 0, 0, 400, 200, 0, false));
            final BufferedImage hovered = paint(canvas, 1);
            assertThat(pixels(hovered)).as("the crosshair shows").isNotEqualTo(pixels(still));
            assertThat(canvas.layer).as("the plot under it is not drawn again").isSameAs(drawn);

            canvas.zoomTo(1, 3);
            paint(canvas, 1);
            final BufferedImage zoomed = canvas.layer;
            assertThat(zoomed).as("zoomed").isNotSameAs(drawn);
            canvas.setData(data);
            paint(canvas, 1);
            final BufferedImage again = canvas.layer;
            assertThat(again).as("other data").isNotSameAs(zoomed);
            canvas.setSize(700, 500);
            paint(canvas, 1);
            assertThat(canvas.layer.getWidth()).as("another size").isEqualTo(700);
            paint(canvas, 2);
            assertThat(canvas.layer.getWidth()).as("a screen of two pixels a point").isEqualTo(1400);
        });
    }

    /// Ten points in each of 710 pixel columns, the values of even columns near 0 and those of odd ones near 10: at
    /// y 5, where no point lies, every column still has the series' color, since a column reaches the last point of the
    /// one before it. One value of 30 in the middle of a column shows at its height, in that column and not beside it.
    @Test
    void aDenseSeriesIsDrawnWithoutGapsToItsExtremes() throws Exception {
        final int columns = 710; // the plot's width in a canvas of 800, so x is the pixel column
        final int spike = 300;
        final double[] x = new double[columns * 10 + 1];
        final double[] y = new double[x.length];
        for (int i = 0; i < x.length; i++) {
            x[i] = i / 10 + i % 10 * 0.04;
            y[i] = i / 10 % 2 * 10 + i % 10 * 0.01;
        }
        y[spike * 10 + 5] = 30;
        SwingUtilities.invokeAndWait(() -> {
            final PlotCanvas canvas = new PlotCanvas();
            final PlotCanvas.Prepared data = PlotCanvas.prepare(
                    new ViewSpec.Plot("x", "y", false, List.of(new ViewSpec.Series("s", x, y))));
            canvas.setData(data);
            canvas.setSize(800, 500);
            paint(canvas, 1);
            final Rectangle area = new Rectangle(70, 26, columns, 432);
            final int color = data.series().getFirst().color().getRGB();
            for (int c = 1; c < columns; c++) {
                assertThat(canvas.layer.getRGB(area.x + c, canvas.py(5, area))).as("column " + c).isEqualTo(color);
            }
            final int top = canvas.py(30, area);
            assertThat(canvas.layer.getRGB(area.x + spike, top)).as("the spike").isEqualTo(color);
            assertThat(canvas.layer.getRGB(area.x + spike - 1, top)).as("beside it").isNotEqualTo(color);
        });
    }

    private static BufferedImage paint(final PlotCanvas canvas, final int scale) {
        final BufferedImage img = new BufferedImage(canvas.getWidth() * scale, canvas.getHeight() * scale,
                BufferedImage.TYPE_INT_ARGB);
        final Graphics2D g = img.createGraphics();
        g.scale(scale, scale);
        canvas.paint(g);
        g.dispose();
        return img;
    }

    private static int[] pixels(final BufferedImage img) {
        return img.getRGB(0, 0, img.getWidth(), img.getHeight(), null, 0, img.getWidth());
    }
}
