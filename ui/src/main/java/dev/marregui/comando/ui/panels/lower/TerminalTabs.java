package dev.marregui.comando.ui.panels.lower;

import java.awt.CardLayout;
import java.awt.Container;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.swing.JComponent;
import javax.swing.JPanel;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.widgets.terminal.TerminalWidget;

/**
 * One terminal per editor panel, shown for the focused panel. A shell starts the first time its panel's
 * terminal is shown, in the working directory of the panel's session at that moment, else the home
 * directory; an exit bar and a restart use the directory of the panel's session in the latest rendered
 * state when the bar shows and when Restart is clicked. A shell the user stopped stays stopped until it is
 * started, restarted or clicked, or its tab is shown again. Agents reach the terminals through
 * {@link TerminalAccess}, which creates and starts them without showing them. A floating window's tabs show the main
 * window's terminals: one moves to the window that shows its panel, its shell running on.
 */
public final class TerminalTabs {

    /** How long the job checks of a quit or a panel close may take together, whatever the number of shells. */
    static final long CHECK_MILLIS = 2_000;

    private final CardLayout layout = new CardLayout();
    private final JPanel cards = new JPanel(layout);
    /** The main window's, which holds every terminal, whatever window shows it; this one there. */
    private final TerminalTabs owner;
    private final Map<PanelId, TerminalWidget> terminals;
    private final Function<Path, TerminalWidget> factory;
    /** The panels whose shell the user stopped: a render does not start them again. */
    private final Set<PanelId> stopped;
    /** The working directory each terminal last took from its panel's session, by panel; empty for home. */
    private final Map<PanelId, String> bound;
    private PanelId shown;
    /** The panel whose terminal the last render showed with the Terminal tab in front; null when the tab was not. */
    private PanelId visibleFor;
    /** The latest state rendered or acted on: where each terminal's exit bar and Restart read the directory. */
    private AppState last;

    public TerminalTabs() {
        this(TerminalWidget::new);
    }

    /** Terminals made by {@code factory} from their first directory, for tests. */
    TerminalTabs(final Function<Path, TerminalWidget> factory) {
        this.owner = this;
        this.factory = factory;
        this.terminals = new HashMap<>();
        this.stopped = new HashSet<>();
        this.bound = new HashMap<>();
    }

    /** A floating window's view of {@code owner}'s terminals. */
    TerminalTabs(final TerminalTabs owner) {
        this.owner = owner;
        this.factory = owner.factory;
        this.terminals = owner.terminals;
        this.stopped = owner.stopped;
        this.bound = owner.bound;
    }

    /** "man cat in notes' Terminal tab": a job a question names, with where it runs, comando's own terminal. */
    public static String jobLine(final String job, final String panelTitle) {
        return job + " in " + panelTitle + (panelTitle.endsWith("s") ? "'" : "'s") + " Terminal tab";
    }

    public JComponent component() {
        return cards;
    }

    /**
     * Shows the focused panel's terminal; starts its shell when {@code visible} and not yet started, unless the user
     * stopped it and the tab has stayed in front on the same panel since. Every terminal whose shell is not running
     * takes its panel's current directory, so the next start, a send or a restart opens the shell where the panel's
     * session works.
     */
    public void render(final AppState s, final boolean visible) {
        last = s;
        bound.keySet().removeIf(id -> s.panel(id).isEmpty());
        terminals.forEach((id, t) -> s.panel(id).ifPresent(p -> follow(t, s, p)));
        final PanelId id = s.focused();
        final TerminalWidget before = terminals.get(id);
        final boolean moved = before != null && before.component().getParent() != cards;
        final TerminalWidget t = show(s);
        if (t.isStarted() || visible && !moved && !id.equals(visibleFor)) {
            // started again by a click, or its tab shown anew, not in another window: a stop no longer holds
            stopped.remove(id);
        }
        visibleFor = visible ? id : null;
        if (visible && !t.isStarted() && !stopped.contains(id)) {
            start(t, s);
        }
    }

    /**
     * The panel's terminal, created without being shown when it has none: the card in front and the focused panel stay
     * as they are. A new terminal opens in the directory of the panel's session in the latest state, else the home
     * directory.
     */
    public TerminalWidget ensure(final PanelId panel) {
        return terminals.computeIfAbsent(panel, k -> {
            final Path dir = currentDirectory(k);
            return create(k, dir == null ? Path.of(System.getProperty("user.home")) : dir);
        });
    }

    /** The focused panel's terminal, null before the panel's terminal was first rendered. */
    public TerminalWidget focused() {
        return shown == null ? null : terminals.get(shown);
    }

    /** Restarts the focused panel's shell in the working directory of the panel's session now. */
    public void restartFocused(final AppState s) {
        final TerminalWidget t = show(s);
        stopped.remove(s.focused());
        t.close();
        start(t, s);
    }

    /** Whether the focused panel's shell runs; false before its terminal was first rendered. */
    public boolean focusedRunning() {
        final TerminalWidget t = focused();
        return t != null && t.isRunning();
    }

    /** Starts the focused panel's shell, when it is not running, in the working directory of the panel's session. */
    public void startFocused(final AppState s) {
        final TerminalWidget t = show(s);
        stopped.remove(s.focused());
        if (!t.isRunning()) {
            start(t, s);
        }
    }

    /**
     * Stops the focused panel's shell and what runs in it, and frees its emulator; it stays stopped until it is
     * started, restarted or clicked, or its tab is shown again.
     */
    public void stopFocused() {
        if (shown != null) {
            stop(shown);
        }
    }

    /**
     * Stops the panel's shell and what runs in it, and frees its emulator, as {@link #stopFocused} does for the focused
     * panel; nothing when the panel has no terminal.
     */
    public void stop(final PanelId panel) {
        final TerminalWidget t = terminals.get(panel);
        if (t != null) {
            t.close();
            stopped.add(panel);
        }
    }

    /**
     * Starts the focused panel's shell when it is not running, in the current directory, and gives it the
     * keyboard. Safe right after a render: the terminal is created and shown here when the render did not.
     */
    public void focusShown(final AppState s) {
        final TerminalWidget t = show(s);
        stopped.remove(s.focused());
        if (!t.isRunning()) {
            start(t, s);
        }
        t.focus();
        Edt.later(t::focus); // a terminal added in this event is focusable once it has been laid out
    }

    /** Whether the panel's shell runs a program (a build, a server, an ssh session). */
    public boolean hasRunningJob(final PanelId panel) {
        final TerminalWidget t = terminals.get(panel);
        return t != null && t.hasRunningJob();
    }

    /** The command of the job the panel's shell runs in front, or empty. */
    public Optional<String> runningJob(final PanelId panel) {
        final TerminalWidget t = terminals.get(panel);
        return t == null ? Optional.empty() : t.runningJob();
    }

    /**
     * Finds, off the EDT, the job each listed panel's shell runs in front, and gives {@code answer} on the EDT the
     * panels whose shell runs one, by panel; at once when no listed panel has a running shell. The checks run together,
     * {@link #CHECK_MILLIS} in all; a shell not answered by then counts as running
     * {@link TerminalWidget#UNCHECKED_JOB}, so the question asks.
     */
    public void checkJobs(final Collection<PanelId> panels, final Consumer<Map<PanelId, String>> answer) {
        final Map<PanelId, TerminalWidget.Shell> shells = new LinkedHashMap<>();
        for (final PanelId id : panels) {
            final TerminalWidget t = terminals.get(id);
            if (t != null) {
                t.shell().ifPresent(shell -> shells.put(id, shell));
            }
        }
        if (shells.isEmpty()) {
            answer.accept(Map.of());
            return;
        }
        UiErrands.start("terminal-jobs", () -> {
            final Map<PanelId, String> jobs = TerminalWidget.foregroundJobs(shells, CHECK_MILLIS);
            Edt.later(() -> answer.accept(jobs));
        });
    }

    /** {@link #checkJobs} for every panel's shell. */
    public void checkAllJobs(final Consumer<Map<PanelId, String>> answer) {
        checkJobs(List.copyOf(terminals.keySet()), answer);
    }

    /** Ends the shell of a closed panel. */
    public void forget(final PanelId panel) {
        final TerminalWidget t = terminals.remove(panel);
        if (t != null) {
            t.close();
            final Container holder = t.component().getParent(); // the window that showed it last
            if (holder != null) {
                holder.remove(t.component());
            }
        }
        stopped.remove(panel);
        if (panel.equals(shown)) {
            shown = null;
        }
    }

    public void closeAll() {
        terminals.values().forEach(TerminalWidget::close);
        terminals.clear();
        cards.removeAll();
        stopped.clear();
        shown = null;
        visibleFor = null;
    }

    static Path directory(final AppState s) {
        return directory(s, s.focusedPanel());
    }

    static Path directory(final AppState s, final PanelState panel) {
        return s.session(panel.session()).map(SessionState::spec).map(x -> Path.of(x.workDir()))
                .filter(Files::isDirectory).orElse(Path.of(System.getProperty("user.home")));
    }

    TerminalWidget terminal(final PanelId panel) {
        return terminals.get(panel);
    }

    /** Starts the focused panel's shell in its session's directory, looked for on the disk now. */
    private static void start(final TerminalWidget t, final AppState s) {
        t.setDirectory(directory(s));
        t.start();
    }

    /**
     * Gives a terminal whose shell is not running the directory its panel is bound to. The disk is asked whether the
     * directory exists only when the binding changed: a render follows every intent, on the EDT, and a folder on a
     * volume that does not answer would hold it each time.
     */
    private void follow(final TerminalWidget t, final AppState s, final PanelState p) {
        if (t.isRunning()) {
            bound.remove(p.id());
            return;
        }
        final String named = s.session(p.session()).map(x -> x.spec().workDir()).orElse("");
        if (!named.equals(bound.put(p.id(), named))) {
            t.setDirectory(directory(s, p));
        }
    }

    /** The focused panel's terminal, created and shown; its directory is current when its shell is not running. */
    private TerminalWidget show(final AppState s) {
        last = s;
        final PanelId id = s.focused();
        final TerminalWidget t = terminals.computeIfAbsent(id, k -> create(k, directory(s)));
        follow(t, s, s.focusedPanel());
        final boolean elsewhere = t.component().getParent() != cards;
        if (elsewhere) {
            cards.add(t.component(), id.value()); // leaves the window that showed it; the shell runs on
        }
        if (elsewhere || !id.equals(shown)) {
            shown = id;
            layout.show(cards, id.value());
        }
        return t;
    }

    private TerminalWidget create(final PanelId panel, final Path dir) {
        final TerminalWidget w = factory.apply(dir);
        w.setDirectorySource(() -> owner.currentDirectory(panel));
        cards.add(w.component(), panel.value());
        return w;
    }

    /** The directory of {@code panel}'s session in the latest state, or null when the panel is gone from it. */
    private Path currentDirectory(final PanelId panel) {
        final AppState s = last;
        return s == null ? null : s.panel(panel).map(p -> directory(s, p)).orElse(null);
    }
}
