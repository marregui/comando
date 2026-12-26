package dev.marregui.comando.ui.shell;

import java.util.HashSet;
import java.util.Set;

/**
 * Renders each part of the window on its own: one that throws leaves its last picture, and the parts after it still
 * render. EDT only.
 */
final class RenderGuard {

    private static final System.Logger LOG = System.getLogger(RenderGuard.class.getName());

    private final Set<String> failing = new HashSet<>();

    /**
     * Runs {@code render}. A failure is logged when {@code part} starts to fail, not again until it has rendered: a
     * render follows every intent.
     */
    void run(final String part, final Runnable render) {
        try {
            render.run();
            failing.remove(part);
        } catch (final RuntimeException e) {
            if (failing.add(part)) {
                LOG.log(System.Logger.Level.ERROR, "part of the window did not render [part=" + part + ']', e);
            }
        }
    }
}
