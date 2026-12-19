package dev.marregui.comando.ui.panels.editor;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.util.Optional;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JPanel;

import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * The panel's header: the connection's toggle and name, then the tools (the browser, the outline, Preview or Edit,
 * Run, Stop, Locate, Clear), each shown, enabled and named as the panel stands. The panel hears their clicks. EDT only.
 */
final class PanelHeader {

    /** The most characters of a connection's name shown beside its icon; the tooltip has it whole. */
    static final int NAME_CHARS = 24;
    /** A tooltip is one short line (`UiKeysTest`). */
    static final int TIP_CHARS = 80;

    private final JPanel root = new JPanel(new BorderLayout());
    private final JButton connection = EditorPanel.chip();
    private final JButton connectionToggle = EditorPanel.iconButton();
    private final JButton run = EditorPanel.iconButton();
    private final JButton stop = EditorPanel.iconButton();
    /** Empties the panel's own text in one step ⌘Z takes back; a document, a file of its own, is never emptied here. */
    private final JButton clear = EditorPanel.iconButton();
    /**
     * Shows where the panel comes from in the sidebar (record 119): a document's file in the folder tab that holds
     * it, else the panel's session in the Sessions tab; not there for a panel with neither.
     */
    private final JButton locate = EditorPanel.iconButton();
    /** Shows the other view: the rendered Markdown while the text is edited, the text while it shows rendered. */
    private final JButton mode = EditorPanel.iconButton();
    /** Opens an HTML document in the browser, which renders it; shown for HTML only. */
    private final JButton browser = EditorPanel.iconButton();

    /** The header with {@code outline}, the Outline button, among its tools. */
    PanelHeader(final JButton outline) {
        run.setIcon(Icons.get("play"));
        run.getAccessibleContext().setAccessibleName("Run");
        stop.setIcon(Icons.get("stop"));
        stop.getAccessibleContext().setAccessibleName("Stop");
        clear.setIcon(Icons.get("clear"));
        clear.getAccessibleContext().setAccessibleName("Clear");
        browser.setIcon(Icons.get("browser"));
        connectionToggle.getAccessibleContext().setAccessibleName("Connect or disconnect");
        root.setBorder(BorderFactory.createEmptyBorder(4, Theme.GAP, 4, Theme.GAP));
        // the tools at the right, the connection first: its icon connects or disconnects and shows the state, its name
        // binds another; icons close together
        final JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 2, 0));
        right.add(connectionToggle);
        right.add(connection);
        run.setToolTipText(KeyText.of("Run the selection or block (⌘⏎); to Claude ⌘⇧⏎, as SQL ⌥⏎"));
        stop.setToolTipText(KeyText.of("Stop the running SQL or interrupt the session (⌘.)"));
        clear.setToolTipText(KeyText.of("Clear the text (⌘Z brings it back)"));
        // a click leaves the keyboard in the editor, ready for the next edit or run: every icon button is unfocusable
        browser.setToolTipText("Open the page in the browser");
        browser.getAccessibleContext().setAccessibleName("Open in the browser");
        browser.setVisible(false);
        right.add(browser);
        right.add(outline);
        right.add(mode);
        right.add(run);
        right.add(stop);
        right.add(locate);
        right.add(clear);
        root.add(right, BorderLayout.EAST);
    }

    JPanel component() {
        return root;
    }

    JButton connection() {
        return connection;
    }

    JButton connectionToggle() {
        return connectionToggle;
    }

    JButton run() {
        return run;
    }

    JButton stop() {
        return stop;
    }

    JButton clear() {
        return clear;
    }

    JButton locate() {
        return locate;
    }

    JButton mode() {
        return mode;
    }

    JButton browser() {
        return browser;
    }

    /** Clear is offered for the panel's own text while it is edited, and does something only when there is text. */
    void showClear(final boolean document, final boolean previewing, final boolean locked, final boolean hasText) {
        clear.setVisible(!document && !previewing);
        clear.setEnabled(!locked && !previewing && hasText);
    }

    /** The connection and Run work on the text, which a rendered page lacks; Stop stays while something runs. */
    void showTextTools(final boolean previewing, final boolean connectionNamed, final boolean running) {
        connectionToggle.setVisible(!previewing);
        connection.setVisible(!previewing && connectionNamed);
        run.setVisible(!previewing);
        stop.setVisible(!previewing || running);
    }

    /** The Locate button: the files icon for a document, the Sessions tab's for a session's panel, else none. */
    void showLocate(final boolean isFile, final boolean isSession) {
        locate.setVisible(isFile || isSession);
        locate.setIcon(Icons.locate(isFile ? "files" : "session"));
        locate.setToolTipText(isFile ? "Show the file in the sidebar" : "Show the session in the Sessions tab");
        locate.getAccessibleContext().setAccessibleName(isFile ? "Show in Files" : "Show in Sessions");
    }

    void showMode(final boolean previewing, final boolean html) {
        final String label = previewing ? "Edit" : "Preview";
        mode.setIcon(Icons.get(previewing ? "edit" : "preview"));
        final String language = html ? "HTML" : "Markdown";
        mode.setToolTipText(KeyText.of(previewing ? "Edit the " + language + " (⌘⇧M)"
                : "Show the " + (html ? "page" : "Markdown") + " rendered (⌘⇧M)"));
        mode.getAccessibleContext().setAccessibleName(label);
    }

    /**
     * The connection: one icon in the state's colour, a click connects or disconnects; the name beside it binds
     * another.
     */
    void showConnection(final Optional<ConnectionState> c) {
        if (c.isPresent()) {
            final ConnectionState cs = c.get();
            connectionToggle.setIcon(Icons.get(connectionIcon(cs.status())));
            final String name = cut(cs.name(), NAME_CHARS);
            connectionToggle.setToolTipText(cut(name + " " + statusWord(cs.status()) + "; click to "
                    + (cs.status().isUsable() ? "disconnect" : "connect")
                    + "; its name binds another" + (cs.error().isEmpty() ? "" : " · " + cs.error()), TIP_CHARS));
            connection.setText(name + " ▾");
            connection.setToolTipText(
                    cut(cs.spec().label() + "; click to bind another connection or unbind", TIP_CHARS));
        } else {
            connectionToggle.setIcon(Icons.get("database-off"));
            connectionToggle.setToolTipText("No connection; click to bind one");
        }
    }

    /** {@code text}, ending in "…" when it is longer than {@code most} characters. */
    static String cut(final String text, final int most) {
        return text.length() <= most ? text : text.substring(0, most - 1) + "…";
    }

    /** The database icon in the colour of {@code s}: blue open, amber on its way, red failed, grey closed. */
    static String connectionIcon(final Status s) {
        return switch (s) {
            case OPEN -> "database";
            case OPENING, CLOSING -> "database-starting";
            case FAILED -> "database-failed";
            case CLOSED -> "database-off";
        };
    }

    static String statusWord(final Status s) {
        return switch (s) {
            case OPEN -> "connected";
            case OPENING -> "connecting";
            case CLOSING -> "disconnecting";
            case FAILED -> "failed";
            case CLOSED -> "disconnected";
        };
    }

    static Color color(final Status s) {
        return switch (s) {
            case OPEN -> Theme.OK;
            case OPENING, CLOSING -> Theme.ATTENTION;
            case FAILED -> Theme.DANGER;
            case CLOSED -> Theme.MUTED;
        };
    }
}
