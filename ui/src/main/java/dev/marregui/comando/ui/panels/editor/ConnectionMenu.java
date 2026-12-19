package dev.marregui.comando.ui.panels.editor;

import java.awt.Component;
import java.util.Optional;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.ui.kit.icon.IconMenus;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.text.Plain;

/**
 * Binds, connects and disconnects a panel's connection: the menu its name opens, which binds another or unbinds it,
 * and the click on its icon. EDT only.
 */
final class ConnectionMenu {

    private final IntentSink intents;

    ConnectionMenu(final IntentSink intents) {
        this.intents = intents;
    }

    /** The menu that binds one of {@code state}'s connections to {@code panel}, or unbinds the one it has. */
    JPopupMenu menu(final AppState state, final PanelState panel) {
        final JPopupMenu m = new JPopupMenu();
        for (final ConnectionState c : state.connections()) {
            m.add(IconMenus.item(Plain.text(c.name() + "  " + c.spec().label()), "database",
                    () -> intents.dispatch(new Intent.BindConnection(panel.id(), c.name()))));
        }
        if (!panel.connection().isEmpty()) {
            m.addSeparator();
            m.add(IconMenus.item("Unbind", "unplug",
                    () -> intents.dispatch(new Intent.BindConnection(panel.id(), ""))));
        }
        if (state.connections().isEmpty()) {
            m.add(new JMenuItem("No connections; Help ▸ Manage connections… adds one",
                    Icons.get("info"))).setEnabled(false);
        }
        return m;
    }

    /** Connects or disconnects the panel's connection; without one, opens the menu that binds one under {@code at}. */
    void toggle(final AppState state, final PanelState panel, final Component at) {
        final Optional<ConnectionState> c = panel.connection().isEmpty() ? Optional.empty()
                : state.connection(panel.connection());
        if (c.isEmpty()) {
            menu(state, panel).show(at, 0, at.getHeight());
            return;
        }
        intents.dispatch(c.get().status().isUsable() ? new Intent.CloseConnection(c.get().name())
                : new Intent.OpenConnection(c.get().name()));
    }
}
