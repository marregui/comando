package dev.marregui.comando.ui.shell;

import javax.swing.JFrame;

import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.ui.contract.capability.FindBar;
import dev.marregui.comando.ui.panels.SidePane;
import dev.marregui.comando.ui.panels.StatusBar;
import dev.marregui.comando.ui.panels.Workspace;
import dev.marregui.comando.ui.panels.lower.LowerPanel;
import dev.marregui.comando.ui.panels.sessions.SessionBar;
import dev.marregui.comando.ui.panels.sessions.SessionsSidebar;
import dev.marregui.comando.ui.widgets.search.SearchHub;

/**
 * The main window's parts and the floating windows, built once on the EDT by the shell; what its collaborators act on.
 */
record ShellParts(
        JFrame frame,
        Workspace workspace,
        LowerPanel lower,
        SidePane side,
        SessionsSidebar sidebar,
        StatusBar status,
        SessionBar sessionBar,
        FindBar findBar,
        DiffWindow diffWindow,
        SearchHub searchHub,
        LivePlots livePlots,
        FloatWindow.All floats) {

    /** The state the main window draws: its own tab in front, while a floating window's panel is the focused one. */
    AppState mainState(final AppState s) {
        return s.focusedPanel().window().isEmpty() ? s
                : workspace.mainFront().filter(id -> s.panel(id).isPresent()).map(s::withFocused).orElse(s);
    }

    /** The frame of the window the commands act in, the focused panel's; so are the three parts below. */
    JFrame actingFrame() {
        return floats.acting().map(FloatWindow::frame).orElse(frame);
    }

    LowerPanel actingLower() {
        return floats.acting().map(FloatWindow::lower).orElse(lower);
    }

    SessionBar actingSessionBar() {
        return floats.acting().map(FloatWindow::sessionBar).orElse(sessionBar);
    }

    FindBar actingFindBar() {
        return floats.acting().map(FloatWindow::findBar).orElse(findBar);
    }
}
