package dev.marregui.comando.ui.panels.sessions;

import java.awt.Color;
import java.util.List;
import java.util.function.Supplier;
import javax.swing.DefaultListCellRenderer;
import javax.swing.ListCellRenderer;

import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.theme.Theme;



/**
 * One connection in the connection dialog's list, one line (records 92, 201): its state icon (the database in blue
 * while connected, grey while not, faint while it connects or closes, red when it failed, one glyph at one size), and
 * its name, in the accent colour while the focused panel uses it, with a red "prod" for a production database. The
 * dialog's form beside the list opens, closes and edits it; the row itself does nothing on a click.
 */
public final class ConnectionRow extends IconRow {

    private ConnectionRow() {
        info.setVisible(false);
    }

    /**
     * The renderer of a list of connection names: each name as its connection's row, read from {@code state} at each
     * paint; a name with no connection in it, as one being added, as plain text.
     */
    public static ListCellRenderer<String> renderer(final Supplier<AppState> state) {
        final ConnectionRow row = new ConnectionRow();
        final DefaultListCellRenderer plain = new DefaultListCellRenderer();
        return (list, name, index, selected, focus) -> {
            final AppState s = state.get();
            final ConnectionState c = s == null ? null
                    : s.connections().stream().filter(x -> x.name().equals(name)).findFirst().orElse(null);
            if (c == null) {
                return plain.getListCellRendererComponent(list, name, index, selected, focus);
            }
            return row.show(c, s.focusedPanel().connection().equals(name), selected ? list.getSelectionBackground()
                    : list.getBackground(), selected ? list.getSelectionForeground() : list.getForeground());
        };
    }

    /** What the palette's Copy details puts on the clipboard, one fact a line; never the password. */
    public static String details(final ConnectionState c) {
        final ConnectionSpec s = c.spec();
        final StringBuilder sb = new StringBuilder();
        sb.append("Connection: ").append(s.name()).append('\n');
        sb.append("Host: ").append(s.host()).append(':').append(s.port()).append('\n');
        sb.append("Database: ").append(s.database()).append('\n');
        if (!s.user().isEmpty()) {
            sb.append("User: ").append(s.user()).append('\n');
        }
        sb.append("TLS: ").append(s.sslMode()).append('\n');
        sb.append("Status: ").append(stateText(c)).append('\n');
        if (s.prod()) {
            sb.append("Production: Claude's writes are refused\n");
        }
        return sb.toString();
    }

    /** Shows {@code c}: the name in the accent colour when the focused panel uses it ({@code focused}). */
    ConnectionRow show(final ConnectionState c, final boolean focused, final Color background, final Color foreground) {
        setOpaque(true);
        setBackground(background);
        title(title(c, focused), foreground);
        power.setIcon(Icons.get(icon(c.status())));
        power.setToolTipText(null);
        return this;
    }

    /** The state icon, the same glyph filled in at one size in every state. */
    static String icon(final Status status) {
        return switch (status) {
            case OPEN -> "database";
            case OPENING, CLOSING -> "database-starting";
            case FAILED -> "database-failed";
            case CLOSED -> "database-off";
        };
    }

    /** "connected", "connecting", "disconnecting", "disconnected", or "failed: ‹error›". */
    static String stateText(final ConnectionState c) {
        return switch (c.status()) {
            case OPEN -> "connected";
            case OPENING -> "connecting";
            case CLOSING -> "disconnecting";
            case FAILED -> c.error().isEmpty() ? "failed" : "failed: " + c.error();
            case CLOSED -> "disconnected";
        };
    }

    /** The name, in the accent colour while the focused panel uses it, and "prod" in red. Never wraps. */
    static Title title(final ConnectionState c, final boolean focused) {
        return new Title(c.spec().name(), focused ? Theme.tint().body : null,
                c.spec().prod() ? List.of(new Mark("prod", Theme.DANGER)) : List.of());
    }
}
