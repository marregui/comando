package dev.marregui.comando.ui.kit.desktop;

import java.awt.Component;
import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.awt.Window;
import java.awt.desktop.ScreenSleepEvent;
import java.awt.desktop.ScreenSleepListener;
import java.awt.desktop.SystemSleepEvent;
import java.awt.desktop.SystemSleepListener;
import java.util.ArrayList;
import java.util.List;
import javax.swing.RootPaneContainer;
import javax.swing.Timer;

import dev.marregui.comando.ui.kit.async.Edt;

/**
 * Repaints comando's windows when the screen or the Mac wakes. On macOS the Metal surfaces behind a window can be lost
 * while the display sleeps, and Swing, which is not told, leaves the window black until something repaints each part
 * of it (a click on a panel, a minimise and restore). One repaint runs as the wake is announced and one more
 * {@link #SETTLE_MILLIS} later, for a display whose surfaces are not ready at the first.
 */
public final class WakeRepaint {

    /** How long after a wake the second repaint runs: chosen, not measured; one second is past a display's wake-up. */
    static final int SETTLE_MILLIS = 1_000;

    private WakeRepaint() {
    }

    /** Listens for the screen and the system waking, where the desktop reports them; nothing without a display. */
    public static void install() {
        if (GraphicsEnvironment.isHeadless() || !Desktop.isDesktopSupported()) {
            return;
        }
        final Desktop desktop = Desktop.getDesktop();
        if (desktop.isSupported(Desktop.Action.APP_EVENT_SCREEN_SLEEP)) {
            desktop.addAppEventListener(new ScreenSleepListener() {
                @Override
                public void screenAboutToSleep(final ScreenSleepEvent e) {
                    // a window is repainted when the screen wakes, not before it sleeps
                }

                @Override
                public void screenAwoke(final ScreenSleepEvent e) {
                    awoke(WakeRepaint::repaintWindows);
                }
            });
        }
        if (desktop.isSupported(Desktop.Action.APP_EVENT_SYSTEM_SLEEP)) {
            desktop.addAppEventListener(new SystemSleepListener() {
                @Override
                public void systemAboutToSleep(final SystemSleepEvent e) {
                    // a window is repainted when the system wakes, not before it sleeps
                }

                @Override
                public void systemAwoke(final SystemSleepEvent e) {
                    awoke(WakeRepaint::repaintWindows);
                }
            });
        }
    }

    /** Runs {@code repaint} on the EDT now and once more {@link #SETTLE_MILLIS} later. */
    static void awoke(final Runnable repaint) {
        Edt.later(() -> {
            repaint.run();
            final Timer settle = new Timer(SETTLE_MILLIS, _ -> repaint.run());
            settle.setRepeats(false);
            settle.start();
        });
    }

    /** Repaints each of {@code parts} whole. */
    static void repaint(final List<? extends Component> parts) {
        for (final Component c : parts) {
            c.repaint();
        }
    }

    private static void repaintWindows() {
        final List<Component> parts = new ArrayList<>();
        for (final Window w : Window.getWindows()) {
            if (w.isShowing()) {
                if (w instanceof RootPaneContainer c) {
                    parts.add(c.getRootPane());
                }
                parts.add(w);
            }
        }
        repaint(parts);
    }
}
