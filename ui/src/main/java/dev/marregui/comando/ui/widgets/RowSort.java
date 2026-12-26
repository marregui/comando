package dev.marregui.comando.ui.widgets;

import java.util.function.BooleanSupplier;

/** Orders row indices by a key held elsewhere, without a box per row: a stable merge sort of an {@code int[]}. */
public final class RowSort {

    /** Rows insertion-sorted before the merges start: short runs where a merge pass costs more than it saves. */
    private static final int RUN = 32;

    private RowSort() {
    }

    /**
     * Rows {@code 0..rows-1} in the ascending order of {@code by}, equal rows in row order: runs of {@link #RUN} by
     * insertion, then merges of doubling width, each taking the left row on a tie. Null once {@code stale}, asked
     * before each merge pass, says the order is no longer wanted.
     */
    public static int[] stable(final int rows, final RowOrder by, final BooleanSupplier stale) {
        int[] a = new int[rows];
        for (int i = 0; i < rows; i++) {
            a[i] = i;
        }
        for (int lo = 0; lo < rows; lo += RUN) {
            final int hi = Math.min(lo + RUN, rows);
            for (int i = lo + 1; i < hi; i++) {
                final int v = a[i];
                int j = i - 1;
                while (j >= lo && by.compare(a[j], v) > 0) {
                    a[j + 1] = a[j];
                    j--;
                }
                a[j + 1] = v;
            }
        }
        int[] b = new int[rows];
        // long: twice the width of the last pass over more than 2^30 rows is past an int
        for (long width = RUN; width < rows; width *= 2) {
            if (stale.getAsBoolean()) {
                return null;
            }
            for (long lo = 0; lo < rows; lo += 2 * width) {
                final int mid = (int) Math.min(lo + width, rows);
                final int hi = (int) Math.min(lo + 2 * width, rows);
                int i = (int) lo;
                int j = mid;
                int k = i;
                while (i < mid && j < hi) {
                    b[k++] = by.compare(a[j], a[i]) < 0 ? a[j++] : a[i++];
                }
                while (i < mid) {
                    b[k++] = a[i++];
                }
                while (j < hi) {
                    b[k++] = a[j++];
                }
            }
            final int[] t = a;
            a = b;
            b = t;
        }
        return a;
    }

    /** Compares two rows by their key, as a {@link java.util.Comparator} of row indices would. */
    @FunctionalInterface
    public interface RowOrder {
        int compare(int a, int b);
    }
}
