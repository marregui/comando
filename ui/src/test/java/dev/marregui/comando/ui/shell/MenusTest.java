package dev.marregui.comando.ui.shell;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.Consumer;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.ui.kit.action.ActionRegistry;
import dev.marregui.comando.ui.kit.action.Command;
import dev.marregui.comando.ui.kit.action.MenuEntry;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.theme.GroundIcon;
import dev.marregui.comando.ui.kit.theme.NamedTheme;
import dev.marregui.comando.ui.panels.sessions.SessionsSidebar;

import static org.assertj.core.api.Assertions.assertThat;

/// [Menus] declares the menu bar, the corner buttons, their icons, tooltips and the areas of commands in no menu.
/// - The bar is Edit, Find, then Help, flat, the palette, the connections' dialog, then the help items.
/// - The corner holds the plots, and the server only when there is one; the shell has no button.
/// - Every item and button has an icon that exists and a tooltip of at most 80 characters; no tooltip outlives its
///   item.
/// - A command is in a menu or in an area, never both.
/// - Separators sit only between entries.
class MenusTest {

    /// A folder tab's menu gains the folders window, the Kit tab's also the kit jobs window; no other tab gains either
    /// (record 152).
    @Test
    void theFolderTabsGainTheFoldersWindowAndTheKitTabTheJobs() {
        assertThat(Menus.folderTab(SessionsSidebar.KIT)).containsExactly("files.settings", "files.jobs");
        assertThat(Menus.folderTab(SessionsSidebar.BRAIN)).containsExactly("files.settings");
        assertThat(Menus.folderTab(SessionsSidebar.SESSIONS)).as("the Sessions tab").isEmpty();
    }

    /// [Menus#bar] is exactly Edit, Find and Help with the listed item ids in order, no submenus, one separator before
    /// Find in files and the search's hits, and two in Help, around the connections' dialog.
    @Test
    void editFindThenHelpFlatThePaletteThenTheHelp() {
        final List<MenuEntry.Menu> bar = Menus.bar();
        assertThat(bar).extracting(MenuEntry.Menu::title).as("after macOS's application menu").containsExactly("Edit",
                "Find", "Help");
        assertThat(ids(bar)).containsExactly(
                "edit.undo", "edit.redo", "edit.cut", "edit.copy", "edit.paste", "edit.selectAll",
                "view.find", "view.findNext", "view.findPrevious", "view.findInFiles",
                "view.nextHit", "view.previousHit",
                "view.palette", "connection.dialog", "help.tutorial", "help.keys", "help.markdown", "help.log",
                "help.cdbLog", "help.dataRoot");
        assertThat(submenus(bar)).as("flat: the themes are the swatch's").isEmpty();
        assertThat(bar.get(1).entries().stream().filter(MenuEntry.Separator.class::isInstance).count())
                .as("one separator between the view's Find and the window's").isEqualTo(1);
        assertThat(bar.get(2).entries().stream().filter(MenuEntry.Separator.class::isInstance).count())
                .as("the connections' dialog between the palette and the help").isEqualTo(2);
    }

    /// Help holds the connections' dialog, their one place since the sidebar lost its tab (record 201): its item runs
    /// `connection.dialog`, the palette's command, and has an icon and a tooltip.
    @Test
    void helpHoldsTheConnectionDialogWhoseItemRunsIt() {
        final ActionRegistry actions = new ActionRegistry();
        final List<String> ran = new ArrayList<>();
        for (final String id : ids(Menus.bar())) {
            actions.register(Command.of(id, id, null, null, "", () -> ran.add(id)));
        }
        final JMenuBar bar = actions.menuBar(Menus.bar(), Menus::tip, _ -> null);
        final JMenu help = bar.getMenu(bar.getMenuCount() - 1);
        assertThat(help.getText()).isEqualTo("Help");
        final List<JMenuItem> items = new ArrayList<>();
        for (int i = 0; i < help.getItemCount(); i++) {
            if (help.getItem(i) != null && "connection.dialog".equals(help.getItem(i).getText())) {
                items.add(help.getItem(i));
            }
        }
        assertThat(items).as("one item, in Help").hasSize(1);
        items.getFirst().doClick();
        assertThat(ran).as("the item runs connection.dialog").containsExactly("connection.dialog");
        assertThat(Menus.icon("connection.dialog")).isEqualTo("database");
        assertThat(items.getFirst().getToolTipText()).isEqualTo(Menus.tip("connection.dialog")).isNotBlank();
    }

    /// The corner groups plot and cdb buttons; the palette lists the cdb actions under Connection.
    @Test
    void theCornerHoldsThePlotsAndCdbWhenAvailable() {
        assertThat(Menus.corner(true)).containsExactly(List.of("run.plotStop"), List.of("server.start", "server.stop"));
        assertThat(Menus.corner(false)).containsExactly(List.of("run.plotStop"));
        assertThat(Menus.areas()).containsEntry("server.start", "Connection")
                .containsEntry("server.stop", "Connection");
        assertThat(Menus.areas()).containsEntry("terminal.start", "Run").containsEntry("terminal.stop", "Run")
                .containsEntry("terminal.restart", "Run");
    }

    /// Every placed id has an icon whose SVG is a resource and a non-blank tooltip of at most 80 characters, the bar's
    /// titles have no icon, [Menus#TIPS] holds exactly the placed ids, and each named theme's icon is its swatch.
    @Test
    void everyItemAndButtonHasAnIconThatExistsAndATooltip() {
        final List<String> placed = new ArrayList<>(ids(Menus.bar()));
        Menus.corner(true).forEach(placed::addAll);
        for (final String id : placed) {
            assertThat(Menus.icon(id)).as(id + " has an icon").isNotNull();
            assertThat(MenusTest.class.getResource("/icons/" + Menus.icon(id) + ".svg"))
                    .as(id + "'s icon is a resource").isNotNull();
            assertThat(Menus.tip(id)).as(id + " has a tooltip").isNotBlank().hasSizeLessThanOrEqualTo(80);
        }
        assertThat(Menus.bar()).as("the bar's own titles are words, as macOS draws them")
                .allMatch(m -> m.icon() == null);
        assertThat(Menus.TIPS.keySet()).as("no tooltip for an item or button that is gone")
                .isEqualTo(new HashSet<>(placed));
        // the window asks for the areas once the theme files are read, which paints the themes' swatches
        Menus.areas();
        for (final NamedTheme t : NamedTheme.values()) {
            assertThat(Icons.get(Menus.icon(t.commandId()))).as(t + "'s icon in the palette is its swatch")
                    .isInstanceOf(GroundIcon.class);
        }
    }

    /// No id is placed twice, [Menus#areas] holds no menu item, every corner command has an area, sample commands map
    /// to their areas, and every act of a session's or a connection's menu in the sidebar has its place in the palette.
    @Test
    void aCommandIsInAMenuOrInAnAreaNeverBoth() {
        final List<String> placed = ids(Menus.bar());
        assertThat(new HashSet<>(placed)).hasSameSizeAs(placed);
        assertThat(Menus.areas().keySet()).doesNotContainAnyElementsOf(placed);
        assertThat(Menus.areas()).as("the corner's commands are in no menu: each has its area")
                .containsKeys(Menus.corner(true).stream().flatMap(List::stream).toArray(String[]::new));
        assertThat(Menus.areas()).containsEntry("run", "Run").containsEntry("session.model.opus", "Session ▸ Model")
                .containsEntry("session.model.sol", "Session ▸ Model")
                .containsEntry("panel.9", "Panels").containsEntry("theme.slate_silver", "Theme")
                .containsEntry("view.results.alt", "Window").doesNotContainKey("view.lastPrompt");
        assertThat(Menus.areas()).as("the session bar's and the session menu's acts, in the palette too")
                .containsEntry("session.reflect", "Session").containsEntry("session.compact", "Session")
                .containsEntry("session.clearConversation", "Session").doesNotContainKey("session.checkpoint")
                .containsEntry("session.fresh", "Session").containsEntry("session.rewrite", "Session")
                .containsEntry("session.copyDetails", "Session").containsEntry("session.clone", "Session")
                .containsEntry("session.remove", "Session");
        assertThat(Menus.areas()).as("the connection menu's acts, in the palette too")
                .containsEntry("connection.test", "Connection").containsEntry("connection.copyDetails", "Connection")
                .containsEntry("connection.clone", "Connection").containsEntry("connection.remove", "Connection");
        assertThat(Menus.areas().keySet()).as("one icon set, no command to choose another")
                .noneMatch(id -> id.startsWith("icons."));
    }

    /// Every menu and submenu is non-empty, starts and ends with an entry, and has no two separators in a row.
    @Test
    void separatorsOnlyBetweenEntries() {
        Menus.bar().forEach(top -> walk(top, m -> {
            final List<MenuEntry> e = m.entries();
            assertThat(e).as(m.title()).isNotEmpty();
            assertThat(e.getFirst()).as(m.title() + " starts with an entry").isNotInstanceOf(MenuEntry.Separator.class);
            assertThat(e.getLast()).as(m.title() + " ends with an entry").isNotInstanceOf(MenuEntry.Separator.class);
            for (int i = 1; i < e.size(); i++) {
                assertThat(e.get(i) instanceof MenuEntry.Separator && e.get(i - 1) instanceof MenuEntry.Separator)
                        .as(m.title() + " has no double line").isFalse();
            }
        }));
    }

    private static void walk(final MenuEntry.Menu m, final Consumer<MenuEntry.Menu> visit) {
        visit.accept(m);
        for (final MenuEntry e : m.entries()) {
            if (e instanceof MenuEntry.Menu sub) {
                walk(sub, visit);
            }
        }
    }

    private static List<String> ids(final List<MenuEntry.Menu> bar) {
        final List<String> ids = new ArrayList<>();
        bar.forEach(m -> walk(m, x -> x.entries().stream().filter(MenuEntry.Item.class::isInstance)
                .forEach(i -> ids.add(((MenuEntry.Item) i).id()))));
        return ids;
    }

    private static List<MenuEntry.Menu> submenus(final List<MenuEntry.Menu> bar) {
        final List<MenuEntry.Menu> subs = new ArrayList<>();
        bar.forEach(top -> walk(top, m -> {
            if (m != top) {
                subs.add(m);
            }
        }));
        return subs;
    }
}
