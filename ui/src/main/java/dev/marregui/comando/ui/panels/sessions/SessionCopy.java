package dev.marregui.comando.ui.panels.sessions;

import java.awt.datatransfer.StringSelection;
import java.awt.datatransfer.Transferable;
import java.util.List;
import java.util.function.Function;
import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.TransferHandler;

import dev.marregui.comando.core.state.SessionState;



/**
 * What ⌘C, and Edit ▸ Copy, which forwards it, copy from the session list: the selected sessions' details, one block
 * each.
 */
final class SessionCopy extends TransferHandler {

    private final JList<SessionState> sessions;
    private final Function<SessionState, String> details;

    SessionCopy(final JList<SessionState> sessions, final Function<SessionState, String> details) {
        this.sessions = sessions;
        this.details = details;
    }

    @Override
    public int getSourceActions(final JComponent c) {
        return COPY;
    }

    @Override
    protected Transferable createTransferable(final JComponent c) {
        final List<SessionState> selected = sessions.getSelectedValuesList();
        return selected.isEmpty() ? null
                : new StringSelection(String.join("\n", selected.stream().map(details).toList()));
    }
}
