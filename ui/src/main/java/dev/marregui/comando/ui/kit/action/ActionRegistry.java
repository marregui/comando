package dev.marregui.comando.ui.kit.action;

import java.awt.event.ActionEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import javax.swing.AbstractAction;
import javax.swing.Action;
import javax.swing.ButtonGroup;
import javax.swing.JComponent;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JRadioButtonMenuItem;
import javax.swing.KeyStroke;
import javax.swing.event.MenuEvent;
import javax.swing.event.MenuListener;

import dev.marregui.comando.ui.kit.icon.Icons;

/** The registry of commands. Widgets register; the shell builds menus, bindings and the palette from it. */
public final class ActionRegistry {

    /** The client property of a menu item that names its command. */
    private static final String ID = "comando.command";

    private final Map<String, Command> commands = new LinkedHashMap<>();
    /** Every menu item built from a command, so {@link #refresh} can keep their enabled state current. */
    private final List<JMenuItem> built = new ArrayList<>();
    /** The ids of the commands the menu bar holds, whose keys are their items' accelerators. */
    private final Set<String> inMenus = new HashSet<>();
    /** The commands that are one choice of several, by id: whether each is the one chosen now. */
    private final Map<String, BooleanSupplier> choices = new HashMap<>();

    /** The Swing action of {@code c}: enabled while the command can run, with its key as the accelerator. */
    public static Action action(final Command c) {
        final AbstractAction a = new AbstractAction(c.label(), c.icon() == null ? null : Icons.get(c.icon())) {
            @Override
            public void actionPerformed(final ActionEvent e) {
                if (c.enabled().getAsBoolean()) {
                    c.run().run();
                }
            }

            @Override
            public boolean isEnabled() {
                return c.enabled().getAsBoolean();
            }
        };
        a.putValue(Action.ACCELERATOR_KEY, c.key());
        return a;
    }

    public void register(final Command command) {
        if (commands.putIfAbsent(command.id(), command) != null) {
            throw new IllegalArgumentException("command registered twice [id=" + command.id() + "]");
        }
    }

    /**
     * Makes command {@code id} one choice of several: its menu item is a radio item, ticked while {@code chosen} holds,
     * asked as its menu opens. Call it before {@link #menuBar}.
     */
    public void choice(final String id, final BooleanSupplier chosen) {
        choices.put(id, chosen);
    }

    public List<Command> all() {
        return List.copyOf(commands.values());
    }

    public Command get(final String id) {
        return commands.get(id);
    }

    /**
     * The command {@code key} runs: the first enabled one bound to it, else the first bound to it (disabled, so the
     * key goes on to the focused component), or null. Two commands may share a key when at most one is enabled at a
     * time, as ⌘W closes the view that has the keyboard, else the panel.
     */
    public Command forKey(final KeyStroke key) {
        Command first = null;
        for (final Command c : commands.values()) {
            if (key.equals(c.key())) {
                if (c.enabled().getAsBoolean()) {
                    return c;
                }
                if (first == null) {
                    first = c;
                }
            }
        }
        return first;
    }

    /** Runs command {@code id} when it is registered and can run now. */
    public void run(final String id) {
        final Command c = commands.get(id);
        if (c != null && c.enabled().getAsBoolean()) {
            c.run().run();
        }
    }

    /**
     * Binds the keys of commands that are in no menu in {@code root}'s window-wide input map. Commands in a
     * menu get their key as the menu item's accelerator; binding both would run them twice. Call it after
     * {@link #menuBar}, which says which commands are in a menu.
     */
    public void bind(final JComponent root) {
        for (final Command c : commands.values()) {
            if (c.key() != null && !inMenus.contains(c.id())) {
                root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(c.key(), c.id());
                root.getActionMap().put(c.id(), action(c));
            }
        }
    }

    /**
     * The menu bar of {@code menus}. Each command it places is named by its path ("Actions") for the palette and
     * the shortcuts list, and gets its key as its item's accelerator; {@link #bind} binds the others. Items grey out,
     * as the palette hides them, when their command cannot run now: each menu asks its items as it opens. An item's
     * tooltip is {@code tips} of its command's id, a submenu's {@code menuTips} of its title; null for none.
     *
     * @throws IllegalArgumentException when an entry names no registered command, or a command is placed twice
     */
    public JMenuBar menuBar(final List<MenuEntry.Menu> menus, final Function<String, String> tips,
                            final Function<String, String> menuTips) {
        final JMenuBar bar = new JMenuBar();
        final Set<String> placed = new HashSet<>();
        for (final MenuEntry.Menu m : menus) {
            bar.add(build(m, m.title(), placed, tips, menuTips));
        }
        return bar;
    }

    /** The menu bar of {@code menus}, without tooltips. */
    public JMenuBar menuBar(final List<MenuEntry.Menu> menus) {
        return menuBar(menus, _ -> null, _ -> null);
    }

    /**
     * Names where each command in no menu belongs ("Session"), for the palette and the shortcuts list. Call it after
     * {@link #menuBar}.
     *
     * @throws IllegalStateException when a command is in no menu and {@code areas} names none for it
     */
    public void areas(final Map<String, String> areas) {
        final List<String> nowhere = new ArrayList<>();
        for (final Command c : List.copyOf(commands.values())) {
            if (!inMenus.contains(c.id())) {
                final String area = areas.get(c.id());
                if (area == null) {
                    nowhere.add(c.id());
                } else {
                    commands.put(c.id(), c.withGroup(area));
                }
            }
        }
        if (!nowhere.isEmpty()) {
            throw new IllegalStateException("commands in no menu and no area [ids=" + nowhere + "]");
        }
    }

    /**
     * Sets every menu item's enabled state from its command now. The macOS menu bar answers a key equivalent
     * from the state it last saw, so the shell calls this when the focus or the state changes: a key whose
     * command cannot run then reaches the focused component instead of a disabled item.
     */
    public void refresh() {
        for (final JMenuItem item : built) {
            final boolean enabled = item.getAction().isEnabled();
            if (item.isEnabled() != enabled) {
                item.setEnabled(enabled);
            }
        }
        syncChoices(built);
    }

    private JMenu build(final MenuEntry.Menu spec, final String path, final Set<String> placed,
                        final Function<String, String> tips,
                        final Function<String, String> menuTips) {
        final JMenu menu = new JMenu(spec.title());
        if (spec.icon() != null) {
            menu.setIcon(Icons.get(spec.icon()));
        }
        menu.setToolTipText(menuTips.apply(spec.title()));
        final List<JMenuItem> items = new ArrayList<>();
        // a menu's choices are one group: choosing one unticks the others before the menu is asked again
        final ButtonGroup group = new ButtonGroup();
        for (final MenuEntry e : spec.entries()) {
            switch (e) {
                case MenuEntry.Separator _ -> menu.addSeparator();
                case MenuEntry.Menu sub -> menu.add(build(sub, path + " ▸ " + sub.title(), placed, tips, menuTips));
                case MenuEntry.Item i -> {
                    Command c = commands.get(i.id());
                    if (c == null) {
                        throw new IllegalArgumentException("the menu names no command [id=" + i.id() + "]");
                    }
                    if (!placed.add(i.id())) {
                        throw new IllegalArgumentException("command placed twice in the menus [id=" + i.id() + "]");
                    }
                    inMenus.add(i.id());
                    c = c.withGroup(path);
                    commands.put(c.id(), c);
                    final BooleanSupplier chosen = choices.get(c.id());
                    final JMenuItem item = chosen == null ? new JMenuItem(action(c))
                            : new JRadioButtonMenuItem(action(c));
                    item.putClientProperty(ID, c.id());
                    if (chosen != null) {
                        group.add(item);
                        item.setSelected(chosen.getAsBoolean());
                    }
                    item.setAccelerator(c.key());
                    item.setToolTipText(tips.apply(c.id()));
                    item.setEnabled(c.enabled().getAsBoolean());
                    items.add(item);
                    built.add(item);
                    menu.add(item);
                }
            }
        }
        menu.addMenuListener(new MenuListener() {
            @Override
            public void menuSelected(final MenuEvent e) {
                for (final JMenuItem item : items) {
                    item.setEnabled(item.getAction().isEnabled());
                }
                syncChoices(items);
            }

            @Override
            public void menuDeselected(final MenuEvent e) {
                // nothing to undo
            }

            @Override
            public void menuCanceled(final MenuEvent e) {
                // nothing to undo
            }
        });
        return menu;
    }

    /** Ticks each radio item of {@code items} whose choice is the one chosen now, and only those. */
    private void syncChoices(final List<JMenuItem> items) {
        for (final JMenuItem item : items) {
            if (item instanceof JRadioButtonMenuItem radio) {
                final BooleanSupplier chosen = choices.get((String) item.getClientProperty(ID));
                if (chosen != null && radio.isSelected() != chosen.getAsBoolean()) {
                    radio.setSelected(chosen.getAsBoolean());
                }
            }
        }
    }
}
