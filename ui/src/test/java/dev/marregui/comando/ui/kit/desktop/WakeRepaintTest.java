package dev.marregui.comando.ui.kit.desktop;

import java.awt.GraphicsEnvironment;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// [WakeRepaint] repaints comando's windows after a wake: once at once and once more after the display settles, both
/// on the EDT; without a display it listens for nothing.
class WakeRepaintTest {

    /// [WakeRepaint#awoke] repaints twice, on the EDT, the second at least [WakeRepaint#SETTLE_MILLIS] after the first,
    /// and not a third time.
    @Test
    void aWakeRepaintsNowAndOnceMoreAfterTheDisplaySettles() throws Exception {
        final List<Long> atNanos = new CopyOnWriteArrayList<>();
        final List<Boolean> onEdt = new CopyOnWriteArrayList<>();
        final CountDownLatch twice = new CountDownLatch(2);
        final CountDownLatch thrice = new CountDownLatch(3);
        WakeRepaint.awoke(() -> {
            atNanos.add(System.nanoTime());
            onEdt.add(SwingUtilities.isEventDispatchThread());
            twice.countDown();
            thrice.countDown();
        });
        assertThat(twice.await(10, TimeUnit.SECONDS)).as("both repaints ran").isTrue();
        assertThat(onEdt).containsExactly(true, true);
        final long gapMillis = TimeUnit.NANOSECONDS.toMillis(atNanos.get(1) - atNanos.get(0));
        assertThat(gapMillis).as("the second waits").isGreaterThanOrEqualTo(WakeRepaint.SETTLE_MILLIS - 50L);
        final boolean third = thrice.await(WakeRepaint.SETTLE_MILLIS * 2L, TimeUnit.MILLISECONDS);
        assertThat(third).as("no third repaint").isFalse();
    }

    /// [WakeRepaint#repaint] asks every part for a whole repaint, once.
    @Test
    void aRepaintReachesEveryPart() {
        final AtomicInteger first = new AtomicInteger();
        final AtomicInteger second = new AtomicInteger();
        final List<JPanel> parts = List.of(counting(first), counting(second));
        first.set(0);
        second.set(0);
        WakeRepaint.repaint(parts);
        assertThat(List.of(first.get(), second.get())).containsExactly(1, 1);
    }

    /// [WakeRepaint#install] in a headless run, as the tests run, returns before it asks the desktop for anything.
    @Test
    void withoutADisplayInstallDoesNothing() {
        assumeTrue(GraphicsEnvironment.isHeadless(), "the tests run headless");
        assertThatCode(WakeRepaint::install).doesNotThrowAnyException();
    }

    private static JPanel counting(final AtomicInteger repaints) {
        return new JPanel() {
            @Override
            public void repaint() {
                repaints.incrementAndGet();
            }
        };
    }
}
