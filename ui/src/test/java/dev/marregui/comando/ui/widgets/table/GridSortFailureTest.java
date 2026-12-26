package dev.marregui.comando.ui.widgets.table;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.view.ViewSpec;

import static org.assertj.core.api.Assertions.assertThat;

/// [GridTable]'s sort that ends without an order.
class GridSortFailureTest {

    /// A sort that fails (no memory for its keys) shows nothing but says so; the next click on that header, on a grid
    /// still unsorted, sorts ascending as a first click does.
    @Test
    void theClickAfterAFailedSortSortsAscending() throws Exception {
        final GridTable grid = new GridTable();
        final AtomicBoolean fails = new AtomicBoolean();
        final List<Runnable> sorts = new ArrayList<>();
        final List<String> notices = new ArrayList<>();
        SwingUtilities.invokeAndWait(() -> {
            grid.refusals = (_, why) -> notices.add(why);
            grid.setSource(new Failing(TableSource.of(new ViewSpec.Table(List.of("t"),
                    List.of(List.of("b"), List.of("a"), List.of("c")))), fails), "t.csv");
            grid.model.sorts = task -> {
                fails.set(true);
                try {
                    task.run();
                } catch (final IllegalStateException _) {
                    // a worker thread's end: nobody above it hears of it
                }
            };
            grid.model.toggleSort(1);
        });
        final int[][] order = new int[1][];
        SwingUtilities.invokeAndWait(() -> {
            order[0] = grid.model.order;
            grid.model.sorts = sorts::add;
            grid.model.toggleSort(1);
        });
        assertThat(fails).as("the first sort failed").isFalse();
        assertThat(order[0]).as("still unsorted").isNull();
        assertThat(notices).containsExactly("Not sorted: the sort failed");
        sorts.getFirst().run();
        SwingUtilities.invokeAndWait(() -> order[0] = grid.model.order);
        assertThat(order[0]).containsExactly(1, 0, 2);
    }

    /// A source whose next read of a text throws once when `fails` is set.
    private record Failing(TableSource source, AtomicBoolean fails) implements TableSource {
        @Override
        public int rowCount() {
            return source.rowCount();
        }

        @Override
        public int columnCount() {
            return source.columnCount();
        }

        @Override
        public String columnName(final int column) {
            return source.columnName(column);
        }

        @Override
        public String typeName(final int column) {
            return source.typeName(column);
        }

        @Override
        public boolean isNumeric(final int column) {
            return source.isNumeric(column);
        }

        @Override
        public boolean isNull(final int row, final int column) {
            return source.isNull(row, column);
        }

        @Override
        public void format(final int row, final int column, final StringBuilder sink) {
            if (fails.getAndSet(false)) {
                throw new IllegalStateException("no memory for the keys");
            }
            source.format(row, column, sink);
        }

        @Override
        public double numeric(final int row, final int column) {
            return source.numeric(row, column);
        }
    }
}
