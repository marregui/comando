package dev.marregui.comando.app;

import javax.swing.SwingUtilities;

import dev.marregui.comando.ui.kit.web.FxToolkit;

/**
 * A child JVM of {@code FxNodeInitUiTest}: starts JavaFX on the EDT as comando's page and video views do, prints the
 * EDT's name and exits, so its class initialization log holds only what the start itself initialized.
 */
public final class FxStartProbe {

    /** The line's prefix, before the EDT's name. */
    static final String STARTED = "fx-start-probe started on ";

    private FxStartProbe() {
    }

    /** No arguments. */
    public static void main(final String[] args) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            FxToolkit.start();
            System.out.println(STARTED + Thread.currentThread().getName());
            System.out.flush();
        });
        System.exit(0);
    }
}
