package dev.marregui.comando.ui.widgets.plot;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [PlotCanvas#timeTicks] over ranges far wider than its largest step, and both kinds of ticks where more are asked
/// for than an axis has.
class PlotLongTimeAxisTest {

    private static final double YEAR_MILLIS = 365d * 86_400_000;

    /// A range of 1e20 ms, which a placed plot's x can hold, still gets ticks.
    @Test
    void anExtremeRangeHasTicks() {
        assertThat(PlotCanvas.timeTicks(0, 1e20, 8)).isNotEmpty();
    }

    /// The range from 0 to the largest `long` of milliseconds has ticks past its first half, not at its left edge only.
    @Test
    void theTicksOfALongRangeSpanIt() {
        final double hiMillis = Long.MAX_VALUE;
        final double[] ticks = PlotCanvas.timeTicks(0, hiMillis, 8);
        assertThat(ticks[ticks.length - 1]).isGreaterThan(hiMillis / 2);
    }

    /// Nanoseconds read as milliseconds: an hour of them has at most 20 ticks where 8 are asked for.
    @Test
    void anHourOfNanosecondsHasFewTicks() {
        final double startNanos = 1.7918e18;
        assertThat(PlotCanvas.timeTicks(startNanos, startNanos + 3.6e12, 8).length).isLessThanOrEqualTo(20);
    }

    /// Two thousand years have at most 20 ticks where 8 are asked for.
    @Test
    void twoThousandYearsHaveFewTicks() {
        assertThat(PlotCanvas.timeTicks(0, 2_000 * YEAR_MILLIS, 8).length).isLessThanOrEqualTo(20);
    }

    /// Asked for as many ticks as an `int` counts, over a range that has more steps than that, both axes have 1,000,
    /// the most an axis has: the count does not wrap to none.
    @Test
    void moreStepsThanAnIntCountsAreCutToTheMostAnAxisHas() {
        assertThat(PlotCanvas.timeTicks(0, Integer.MAX_VALUE, Integer.MAX_VALUE)).hasSize(1000);
        assertThat(PlotCanvas.ticks(0, 1.4 * Integer.MAX_VALUE, Integer.MAX_VALUE)).hasSize(1000);
    }
}
