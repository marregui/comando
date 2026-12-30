package dev.marregui.comando.ui.shell;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Frame;
import java.awt.KeyboardFocusManager;
import java.awt.Window;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import javax.swing.JFrame;
import javax.swing.JMenu;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.InstanceName;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.ui.contract.capability.FindBar;
import dev.marregui.comando.ui.kit.async.Coalescer;
import dev.marregui.comando.ui.panels.Workspace;
import dev.marregui.comando.ui.panels.editor.EditorPanel;
import dev.marregui.comando.ui.panels.lower.LowerPanel;
import dev.marregui.comando.ui.panels.sessions.SessionBar;

/**
 * A floating window (record 205): a frame of its own, no child of the main one, with one of the workspace's strips over
 * the lower panel and the session bar of its tab in front, whatever window has the keyboard. The workspace makes and
 * drops the strip; {@link All} makes and disposes the window with it.
 */
final class FloatWindow {

    /** The size a window opens at: an editor of about 100 columns over a lower panel of about 15 rows. */
    private static final int WIDTH = 900;
    private static final int HEIGHT = 760;

    private final String id;
    private final Workspace workspace;
    private final LowerPanel lower;
    private final SessionBar sessionBar;
    private final TranscriptRegistry transcripts;
    private final FindBar findBar = new FindBar();
    private final JFrame frame = new JFrame();
    private final JSplitPane split;
    private final int dividerSize;
    /** The documents without a session whose lower panel was asked for. */
    private final Set<PanelId> lowerAskedFor = new HashSet<>();
    private final TranscriptFollower transcriptFollower =
            new TranscriptFollower(new Coalescer(this::renderTranscript)::request);
    /** Where the divider was when the lower panel last hid. */
    private int divider = HEIGHT * 6 / 10;

    FloatWindow(final String id, final JTabbedPane strip, final Workspace workspace, final LowerPanel lower,
            final SessionBar sessionBar, final TranscriptRegistry transcripts, final Runnable close) {
        this.id = id;
        this.workspace = workspace;
        this.lower = lower;
        this.sessionBar = sessionBar;
        this.transcripts = transcripts;
        split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, strip, lower.component());
        split.setBorder(null);
        split.setResizeWeight(0.6);
        split.setDividerLocation(divider);
        dividerSize = split.getDividerSize();
        final JPanel south = new JPanel(new BorderLayout());
        south.add(findBar, BorderLayout.NORTH);
        south.add(sessionBar.component(), BorderLayout.SOUTH);
        frame.setName("float");
        frame.getContentPane().add(split, BorderLayout.CENTER);
        frame.getContentPane().add(south, BorderLayout.SOUTH);
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowOpened(final WindowEvent e) {
                final EditorPanel p = workspace.front(id).map(workspace::panel).orElse(null);
                if (p != null) {
                    p.focusTarget().requestFocusInWindow();
                }
            }

            @Override
            public void windowClosing(final WindowEvent e) {
                close.run();
            }
        });
        AppIcon.install(frame);
        frame.setSize(WIDTH, HEIGHT);
        frame.setLocationByPlatform(true);
    }

    JFrame frame() {
        return frame;
    }

    LowerPanel lower() {
        return lower;
    }

    SessionBar sessionBar() {
        return sessionBar;
    }

    FindBar findBar() {
        return findBar;
    }

    /** Shows the lower panel over a document without a session too, asked for while it is in front. */
    void askLower() {
        workspace.front(id).ifPresent(lowerAskedFor::add);
        showLower(true);
    }

    private static void raise(final JFrame window) {
        window.setExtendedState(window.getExtendedState() & ~Frame.ICONIFIED);
        window.toFront();
    }

    private void render(final AppState s) {
        final PanelState front = workspace.front(id).flatMap(s::panel).orElse(null);
        if (front == null) {
            return;
        }
        final AppState mine = s.focused().equals(front.id()) ? s : s.withFocused(front.id());
        showLower(!front.document() || !front.session().isEmpty() || lowerAskedFor.contains(front.id()));
        lower.render(mine);
        sessionBar.render(mine);
        transcriptFollower.follow(front.session().isEmpty() ? null : transcripts.of(front.session()));
        if (findBar.isOpen() && !findBar.targetShowing()) {
            findBar.close();
        }
        frame.setTitle(InstanceName.display(InstanceName.current()) + " — " + front.title());
    }

    private void renderTranscript() {
        lower.renderTranscript(lower.transcriptSession());
    }

    private void showLower(final boolean shown) {
        final Component panel = lower.component();
        if (panel.isVisible() == shown) {
            return;
        }
        if (!shown) {
            divider = split.getDividerLocation();
        }
        panel.setVisible(shown);
        split.setDividerSize(shown ? dividerSize : 0);
        if (shown) {
            split.setDividerLocation(divider);
        }
        split.revalidate();
    }

    private void tick() {
        sessionBar.tick();
        lower.results().tick();
    }

    private void raise() {
        raise(frame);
    }

    private void dispose() {
        transcriptFollower.follow(null);
        frame.dispose();
    }

    /**
     * The floating windows open, by id, and the Window menu that lists them. A render makes and disposes them and never
     * raises one; {@link #raise} does, at a gesture of the user's.
     */
    static final class All {

        private final JFrame main;
        private final Workspace workspace;
        private final Supplier<AppState> state;
        private final IntentSink intents;
        private final BiFunction<String, JTabbedPane, FloatWindow> maker;
        private final Map<String, FloatWindow> windows = new LinkedHashMap<>();
        private final JMenu menu = new JMenu("Window");
        /** The titles the menu lists. */
        private List<String> listed = List.of();
        /** The focused panel at the last render that left the focus in the window the user is in; null before one. */
        private PanelId kept;
        private boolean disposed;

        All(final JFrame main, final Workspace workspace, final Supplier<AppState> state, final IntentSink intents,
                final BiFunction<String, JTabbedPane, FloatWindow> maker) {
            this.main = main;
            this.workspace = workspace;
            this.state = state;
            this.intents = intents;
            this.maker = maker;
            menu.setEnabled(false);
        }

        JMenu menu() {
            return menu;
        }

        /** The floating window that holds the focused panel, which the commands act on; empty for the main one. */
        Optional<FloatWindow> acting() {
            final AppState s = state.get();
            return s == null ? Optional.empty() : Optional.ofNullable(windows.get(s.focusedPanel().window()));
        }

        /** The floating window whose panel shows {@code session}; empty when none does. */
        Optional<FloatWindow> showing(final String session) {
            return state.get().homePanel(session).map(p -> windows.get(p.window()));
        }

        /** The frame of the window {@code window}, the main one's when it is empty or gone. */
        JFrame frame(final String window) {
            final FloatWindow w = windows.get(window);
            return w == null ? main : w.frame;
        }

        /** The id of the window that holds {@code c}: empty text for the main one, no value for a dialog. */
        Optional<String> idOf(final Component c) {
            final Window holder = c instanceof Window w ? w : SwingUtilities.getWindowAncestor(c);
            if (holder == main) {
                return Optional.of("");
            }
            return windows.values().stream().filter(w -> w.frame == holder).map(w -> w.id).findFirst();
        }

        /**
         * The window a link is followed in: the one the user is in, whatever panel an agent focused since, else the
         * focused panel's; empty text for the main one.
         */
        String followed() {
            final Window active = KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
            return Optional.ofNullable(active).flatMap(this::idOf)
                    .orElseGet(() -> state.get().focusedPanel().window());
        }

        /**
         * The window the user is in keeps the focus: moved to a panel of another one, by an agent say, it goes back
         * to the panel of the right side it was in, else to the panel in front here. A window that comes to the front
         * takes it as it is activated.
         */
        void keepFocus() {
            final String window = Optional
                    .ofNullable(KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow())
                    .flatMap(this::idOf).orElse(null);
            if (window == null) {
                return;
            }
            final AppState s = state.get();
            if (s.focusedPanel().window().equals(window)) {
                kept = s.focused();
            } else if (window.isEmpty() && kept != null && s.panel(kept).filter(PanelState::side).isPresent()) {
                intents.dispatch(new Intent.FocusPanel(kept));
            } else {
                focusFront(window);
            }
        }

        /** Takes the user to the main window, where what they asked for shows. */
        void toMain() {
            focusFront("");
            raise("");
        }

        /** {@link #toMain} once a file was read: not over another application the user went to meanwhile. */
        void toMainAfterRead() {
            focusFront("");
            if (KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow() != null) {
                raise("");
            }
        }

        /** Sends a gesture of the user's: the panel it brings forward comes to the front with its window. */
        void dispatch(final Intent i) {
            intents.dispatch(i);
            final AppState s = state.get();
            switch (i) {
                case Intent.FocusPanel f -> raise(s.panel(f.panel()).map(PanelState::window).orElse(""));
                case Intent.OpenSession o when o.window().isEmpty() ->
                        raise(s.homePanel(o.session()).map(PanelState::window).orElse(""));
                default -> {
                }
            }
        }

        /** Focuses the panel in front of {@code window} when another window's panel is the focused one. */
        void focusFront(final String window) {
            if (!state.get().focusedPanel().window().equals(window)) {
                (window.isEmpty() ? workspace.mainFront() : workspace.front(window))
                        .ifPresent(id -> intents.dispatch(new Intent.FocusPanel(id)));
            }
        }

        /**
         * Brings {@code window} to the front; the main one, named by empty text, when the user is not in it: a floating
         * one is active, or the dialog just answered there still is.
         */
        void raise(final String window) {
            final FloatWindow w = windows.get(window);
            if (w != null) {
                w.raise();
            } else if (!windows.isEmpty() && !main.isActive()) {
                FloatWindow.raise(main);
            }
        }

        void render(final AppState s) {
            if (disposed) {
                return; // a render asked for before the end must not open a window again
            }
            final Map<String, JTabbedPane> strips = workspace.floats();
            windows.entrySet().removeIf(e -> {
                final boolean gone = !strips.containsKey(e.getKey());
                if (gone) {
                    e.getValue().dispose();
                }
                return gone;
            });
            strips.forEach((id, strip) -> {
                final FloatWindow before = windows.get(id);
                final FloatWindow w = before == null ? maker.apply(id, strip) : before;
                windows.put(id, w);
                w.render(s);
                if (before == null) {
                    w.frame.setVisible(true);
                }
            });
            list();
        }

        void tick() {
            windows.values().forEach(FloatWindow::tick);
        }

        void dispose() {
            disposed = true;
            windows.values().forEach(FloatWindow::dispose);
            windows.clear();
        }

        /** Lists the windows in the menu, when one opened, closed or changed its title. */
        private void list() {
            final List<String> titles = windows.values().stream().map(w -> w.frame.getTitle()).toList();
            if (titles.equals(listed)) {
                return;
            }
            listed = titles;
            menu.removeAll();
            windows.values().forEach(w -> {
                final JMenuItem item = new JMenuItem(w.frame.getTitle());
                item.addActionListener(_ -> w.raise());
                menu.add(item);
            });
            menu.setEnabled(!windows.isEmpty());
        }
    }
}
