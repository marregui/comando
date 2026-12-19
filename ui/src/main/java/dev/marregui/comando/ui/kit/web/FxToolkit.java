package dev.marregui.comando.ui.kit.web;

import java.awt.GraphicsEnvironment;

import javafx.application.Platform;
import javafx.scene.Node;

/** Starts JavaFX once for this process, for the views that draw with it inside Swing: pages and videos. */
public final class FxToolkit {

    /** Whether JavaFX was started; written and read on the EDT only. */
    private static boolean started;

    private FxToolkit() {
    }

    /**
     * Starts JavaFX on the first call; later calls do nothing. EDT.
     *
     * @throws UnsupportedOperationException when this process has no display, or JavaFX cannot start
     */
    public static void start() {
        if (started) {
            return;
        }
        if (GraphicsEnvironment.isHeadless()) {
            throw new UnsupportedOperationException("cannot start JavaFX without a display [java.awt.headless=true]");
        }
        try {
            Platform.startup(() -> {
            });
        } catch (final IllegalStateException _) {
            // a JFXPanel made elsewhere in this process started it already
        } catch (final RuntimeException | LinkageError e) {
            throw new UnsupportedOperationException("cannot start JavaFX [cause=" + e + ']', e);
        }
        // closing the last view must not end JavaFX: a later view could not start it again
        Platform.setImplicitExit(false);
        // after the start: Node's initializer needs the toolkit; before any view: it is what breaks the cycle
        initializeNode();
        started = true;
    }

    /**
     * Initializes {@link Node} on this thread, before any view exists. {@code Node}'s static initializer reaches
     * {@code NodeHelper}'s, and {@code NodeHelper}'s reaches {@code Node}'s: when the JavaFX thread makes the first
     * node (a page's {@code WebView}) while the EDT adds the first {@code JFXPanel} to a window, which starts at
     * {@code NodeHelper}, each thread holds one class's initialization and waits for the other's, and comando
     * freezes for good. Begun from {@code Node} on one thread, both complete there.
     */
    private static void initializeNode() {
        try {
            Class.forName(Node.class.getName(), true, Node.class.getClassLoader());
        } catch (final ClassNotFoundException | LinkageError e) {
            throw new UnsupportedOperationException("cannot initialize the JavaFX scene graph [cause=" + e + ']', e);
        }
    }
}
