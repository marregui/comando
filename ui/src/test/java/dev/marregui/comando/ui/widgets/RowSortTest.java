package dev.marregui.comando.ui.widgets;

import java.util.Comparator;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/// [RowSort] orders row indices by a key.
/// - the order is the one a stable sort of boxed indices gives, at sizes around its runs and merges
/// - equal rows keep their order and a NaN key sorts last
/// - a sort no longer wanted stops and gives no order
class RowSortTest {

    /// Keys of few distinct values, so most tie: the order equals the platform's stable sort of the same comparison.
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 31, 32, 33, 64, 65, 1_000, 4_097})
    void theOrderIsThatOfAStableSort(final int rows) {
        final double[] keys = new double[rows];
        for (int i = 0; i < rows; i++) {
            keys[i] = i * 7_919L % 13;
        }
        final int[] expected = IntStream.range(0, rows).boxed().sorted(Comparator.comparingDouble(i -> keys[i]))
                .mapToInt(Integer::intValue).toArray();
        assertThat(RowSort.stable(rows, (a, b) -> Double.compare(keys[a], keys[b]), () -> false)).isEqualTo(expected);
    }

    /// Rows 1 and 3 tie and stay in that order; the NaN of row 0 goes last.
    @Test
    void tiesKeepTheirOrderAndNaNIsLast() {
        final double[] keys = {Double.NaN, 2, 1, 2};
        assertThat(RowSort.stable(4, (a, b) -> Double.compare(keys[a], keys[b]), () -> false))
                .containsExactly(2, 1, 3, 0);
    }

    /// A sort found stale before its second merge pass returns null.
    @Test
    void aStaleSortGivesNoOrder() {
        final AtomicInteger asked = new AtomicInteger();
        assertThat(RowSort.stable(1_000, (a, b) -> b - a, () -> asked.incrementAndGet() == 2)).isNull();
        assertThat(asked).hasValue(2);
    }
}
