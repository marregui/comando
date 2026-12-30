package dev.marregui.comando.core.state;

import java.util.Objects;

import dev.marregui.comando.core.model.PanelId;

/**
 * An editor panel's bindings. Its text lives outside the state, in the panel's file.
 *
 * @param connection bound connection name, empty when none
 * @param session    bound session name, empty when none
 * @param document   true for a file opened from outside comando's panels folder (a document from the folder tabs (Kit,
 *                   Brain)): closing it drops it, while a panel of comando's own is kept, closed, until
 *                   it is removed
 * @param side       true when the panel's tab is in the right-hand partition of the workspace, not the main tabs
 *                   (record 141)
 * @param preview    true for the one preview tab: a file shown for a search's hit, replaced by the next one shown,
 *                   kept once pinned (record 141); never saved
 * @param window     the floating window that holds the panel's tab, empty in comando's main window (record 205);
 *                   never saved, so a panel opens in the main window after a restart
 */
public record PanelState(
        PanelId id,
        String title,
        String connection,
        String session,
        boolean document,
        boolean side,
        boolean preview,
        String window
) {

    public PanelState {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(session, "session");
        window = window == null ? "" : window; // a state logged before panels floated has none
    }

    /** A panel of the main window. */
    public PanelState(
            final PanelId id,
            final String title,
            final String connection,
            final String session,
            final boolean document,
            final boolean side,
            final boolean preview
    ) {
        this(id, title, connection, session, document, side, preview, "");
    }

    /** A panel of the main tabs, no preview. */
    public PanelState(
            final PanelId id,
            final String title,
            final String connection,
            final String session,
            final boolean document
    ) {
        this(id, title, connection, session, document, false, false);
    }

    /** A panel of comando's own. */
    public PanelState(final PanelId id, final String title, final String connection, final String session) {
        this(id, title, connection, session, false);
    }

    public PanelState withConnection(final String name) {
        return new PanelState(id, title, name, session, document, side, preview, window);
    }

    public PanelState withSession(final String name) {
        return new PanelState(id, title, connection, name, document, side, preview, window);
    }

    public PanelState withTitle(final String newTitle) {
        return new PanelState(id, newTitle, connection, session, document, side, preview, window);
    }

    /** This panel in the partition when {@code inSide}, else in the main tabs; out of a floating window. */
    public PanelState withSide(final boolean inSide) {
        return new PanelState(id, title, connection, session, document, inSide, preview, "");
    }

    /** This panel as the preview tab when {@code shown}, else as a tab that stays. */
    public PanelState withPreview(final boolean shown) {
        return new PanelState(id, title, connection, session, document, side, shown, window);
    }

    /** This panel in the floating window {@code holder}, or in the main tabs when it is empty. */
    public PanelState withWindow(final String holder) {
        return new PanelState(id, title, connection, session, document, false, preview, holder);
    }

    /** Whether the panel's tab is among the main tabs: neither in the partition nor in a floating window. */
    public boolean inMainTabs() {
        return !side && window.isEmpty();
    }

    /** Whether this panel's tab and {@code other}'s are in the same strip. */
    public boolean sameTabs(final PanelState other) {
        return side == other.side && window.equals(other.window);
    }
}
