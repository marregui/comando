package dev.marregui.comando.ui.panels.sessions;

import java.awt.BorderLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JPanel;

import dev.marregui.comando.ui.kit.action.ToolButton;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.panels.files.FilesShelf;



/**
 * Builds the rail the hidden sidebar collapses to: its first button shows the sidebar again at its width, and one
 * button per tab, in the tabs' icons, shows it at that tab.
 */
final class SidebarRail {

    private SidebarRail() {
    }

    /** The rail, hidden: {@code toggle} shows the sidebar, {@code select} brings a tab to the front first. */
    static JPanel of(final Runnable toggle, final IntConsumer select) {
        final JPanel rail = new JPanel(new BorderLayout());
        rail.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 0, 1, Theme.CARD_BORDER),
                BorderFactory.createEmptyBorder(4, 1, 0, 1)));
        // under the button that shows the sidebar, one per tab: a click shows the sidebar at that tab
        final JPanel railButtons = new JPanel();
        railButtons.setLayout(new BoxLayout(railButtons, BoxLayout.Y_AXIS));
        railButtons.setOpaque(false);
        railButtons.add(ToolButton.of("more", KeyText.of("Show the sidebar (⌘B)"), toggle));
        final List<String[]> railTabs = new ArrayList<>();
        railTabs.add(new String[] {"Sessions", "session"});
        for (final FilesShelf shelf : FilesShelf.values()) {
            railTabs.add(new String[] {shelf.title(), shelf.icon()});
        }
        for (int i = 0; i < railTabs.size(); i++) {
            final int tab = i;
            railButtons.add(Box.createVerticalStrut(Theme.SPACE_XS));
            railButtons.add(ToolButton.of(railTabs.get(i)[1], "Show the sidebar at " + railTabs.get(i)[0], () -> {
                select.accept(tab);
                toggle.run();
            }));
        }
        rail.add(railButtons, BorderLayout.NORTH);
        rail.setVisible(false);
        return rail;
    }
}
