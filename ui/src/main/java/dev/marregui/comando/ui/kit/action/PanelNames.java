package dev.marregui.comando.ui.kit.action;

import java.awt.Component;
import javax.swing.JOptionPane;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.PanelState;

/** The one question that renames a panel, asked by the panel tabs and by the sidebar's panel rows. */
public final class PanelNames {

    private PanelNames() {
    }

    /** Asks for a panel's new name over {@code owner}; a blank answer or a cancel renames nothing. */
    public static void rename(final PanelState panel, final Component owner, final IntentSink intents) {
        final String title = (String) JOptionPane.showInputDialog(owner, "Panel name", "Rename panel",
                JOptionPane.PLAIN_MESSAGE, null, null, panel.title());
        if (title != null && !title.isBlank()) {
            intents.dispatch(new Intent.RenamePanel(panel.id(), title));
        }
    }
}
