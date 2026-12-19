package dev.marregui.comando.ui.shell;

import javax.swing.JFrame;

import dev.marregui.comando.ui.contract.capability.FindBar;
import dev.marregui.comando.ui.panels.SidePane;
import dev.marregui.comando.ui.panels.StatusBar;
import dev.marregui.comando.ui.panels.Workspace;
import dev.marregui.comando.ui.panels.lower.LowerPanel;
import dev.marregui.comando.ui.panels.sessions.SessionBar;
import dev.marregui.comando.ui.panels.sessions.SessionsSidebar;
import dev.marregui.comando.ui.widgets.search.SearchHub;

/** The window's parts, built once on the EDT by the shell; what its collaborators act on. */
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
        LivePlots livePlots) {
}
