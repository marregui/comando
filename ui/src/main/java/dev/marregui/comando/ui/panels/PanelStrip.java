package dev.marregui.comando.ui.panels;

import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.function.IntConsumer;
import javax.swing.JPopupMenu;
import javax.swing.JTabbedPane;
import javax.swing.SwingUtilities;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.panels.editor.EditorPanel;
import dev.marregui.comando.ui.panels.views.TabLook;

/**
 * A strip of tabs that holds panels, the workspace's main one or the right-hand partition's. Gives its panel tabs their
 * close button, menu, double click and focus on a press, and draws the panel that comes to its front; a view's tab in
 * it keeps its own. EDT only.
 */
final class PanelStrip {

    private final JTabbedPane pane;
    private final IntentSink intents;
    private final Owner owner;

    /** Listens to {@code pane} from now, after the listeners it has already. */
    PanelStrip(final JTabbedPane pane, final IntentSink intents, final Owner owner) {
        this.pane = pane;
        this.intents = intents;
        this.owner = owner;
        pane.putClientProperty(TabLook.CLOSE_CALLBACK, (IntConsumer) i -> {
            if (pane.getComponentAt(i) instanceof EditorPanel p) {
                owner.close(p.panel().id());
            }
        });
        pane.addChangeListener(_ -> {
            if (!owner.rendering()) {
                renderFront();
                owner.cameForward(this);
            }
        });
        pane.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(final MouseEvent e) {
                focusOnPress(e);
                popup(e);
            }

            @Override
            public void mouseClicked(final MouseEvent e) {
                pinOrRename(e);
            }

            @Override
            public void mouseReleased(final MouseEvent e) {
                popup(e);
            }
        });
    }

    JTabbedPane pane() {
        return pane;
    }

    /** The panel in front; null when a view is, or no tab. */
    EditorPanel front() {
        return pane.getSelectedComponent() instanceof EditorPanel p ? p : null;
    }

    boolean holds(final EditorPanel view) {
        return pane.indexOfComponent(view) >= 0;
    }

    void bringForward(final EditorPanel view) {
        if (pane.getSelectedComponent() != view) {
            pane.setSelectedComponent(view);
        }
    }

    /** Puts {@code view}'s tab at {@code at}, or last when the strip has fewer tabs. */
    void insert(final String title, final EditorPanel view, final int at) {
        pane.insertTab(title, Icons.get("file"), view, null, Math.min(at, pane.getTabCount()));
    }

    /** Draws the panel in front with the state last rendered; it was only held while hidden. */
    void renderFront() {
        final AppState shown = owner.shown();
        if (shown != null && pane.getSelectedComponent() instanceof EditorPanel p) {
            p.render(p.panel(), shown);
        }
    }

    private void popup(final MouseEvent e) {
        final int i = pane.indexAtLocation(e.getX(), e.getY());
        if (e.isPopupTrigger() && i >= 0 && pane.getComponentAt(i) instanceof EditorPanel) {
            owner.menu(pane, i).show(pane, e.getX(), e.getY());
        }
    }

    /** A press on a panel's tab focuses its panel, also when the tab is in front already and so selects nothing new. */
    private void focusOnPress(final MouseEvent e) {
        final int i = pane.indexAtLocation(e.getX(), e.getY());
        final AppState shown = owner.shown();
        if (!e.isPopupTrigger() && SwingUtilities.isLeftMouseButton(e) && i >= 0 && shown != null
                && pane.getComponentAt(i) instanceof EditorPanel v && !v.panel().id().equals(shown.focused())) {
            intents.dispatch(new Intent.FocusPanel(v.panel().id()));
        }
    }

    /** A double click on a panel's tab pins it when it is the preview tab, else asks for its new name. */
    private void pinOrRename(final MouseEvent e) {
        final int i = pane.indexAtLocation(e.getX(), e.getY());
        if (i >= 0 && e.getClickCount() == 2 && pane.getComponentAt(i) instanceof EditorPanel v) {
            if (v.panel().preview()) {
                intents.dispatch(new Intent.PinPanel(v.panel().id()));
            } else {
                owner.rename(v);
            }
        }
    }

    /** What a strip asks of the workspace that holds it. */
    interface Owner {

        /** The state last rendered; null before the first render. */
        AppState shown();

        /** Whether a render is moving tabs: a tab that comes forward meanwhile was not chosen by the user. */
        boolean rendering();

        /** The close button of the panel's tab was pressed. */
        void close(PanelId panel);

        /** Another tab came to {@code strip}'s front, outside a render. */
        void cameForward(PanelStrip strip);

        /** The menu of the panel's tab at {@code index} of {@code strip}. */
        JPopupMenu menu(JTabbedPane strip, int index);

        /** Asks for the panel's new name. */
        void rename(EditorPanel panel);
    }
}
