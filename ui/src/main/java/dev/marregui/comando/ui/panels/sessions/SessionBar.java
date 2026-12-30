package dev.marregui.comando.ui.panels.sessions;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.Reflection;
import dev.marregui.comando.core.state.SessionEta;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.state.SessionSubject;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.ui.kit.async.Debouncer;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.icon.BlendIcon;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.layout.ShrinkingRow;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.theme.Gauge;
import dev.marregui.comando.ui.kit.theme.SidebarLook;
import dev.marregui.comando.ui.kit.theme.Style;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;
import dev.marregui.comando.ui.panels.editor.EditorPanel;

/**
 * The focused panel's session, under the lower panel (record 105). On the left its chip, the session's state icon, name
 * and branch, whose menu binds, attaches or detaches it; the plug that starts or stops it; the new conversation; then
 * its run's ETA ("Started 16:02 UTC ▸ ETA 16:30 UTC ▸ Elapsed 12 min 00 s"), shown last, so its changing width
 * moves nothing. On the right its model and effort, each a menu that changes it, then its context and, beside it,
 * Reflect, Compact and Clear: Reflect sends the session's checkpoint command alone, its bookmark turning from grey to
 * purple as the context fills towards the checkpoint threshold and blinking from two points below it until the command
 * is sent; Compact and Clear send {@code /compact} and {@code /clear} to the session, a stopped one started first. A
 * panel without a session shows the chip that binds one, and nothing else. While the session runs its checkpoint every
 * control but the plug is off and the ETA, purple, ends with how to carry on (record 130).
 */
public final class SessionBar {

    /** How a session whose checkpoint runs is left: the panel's Stop, which interrupts it (record 130). */
    public static final String LOCKED_HINT = "Stop to carry on";
    /** Wrap up's tooltip. */
    static final String WRAP_UP_TIP = "Wrap up: clear the conversation and panel, stop the session, close the panel";
    /**
     * The ETA's widest, in widths of the digit zero. Set 2026-11-15 from Miguel's screenshot, where a whole estimate
     * filled the bar and cut the session's name. Raised to 80 for the always-on line, which took the activity's place.
     * A longer line ends in an ellipsis and reads whole in the card.
     */
    static final int ETA_COLUMNS = 80;
    private static final long MINUTE_MILLIS = 60_000L;
    /** Between the parts of the ETA's line. */
    private static final String HUD_SEPARATOR = " ▸ ";
    /** The cards' times, in UTC to the second. */
    private static final DateTimeFormatter UTC_SECONDS = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter UTC_DATED_SECONDS = DateTimeFormatter
            .ofPattern("MMM d HH:mm:ss", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final String ETA_CARD = "session-bar:eta";

    private final IntentSink intents;
    private final JPanel root = new JPanel(new BorderLayout());
    private final JButton session = EditorPanel.chip();
    private final JButton toggle = EditorPanel.iconButton();
    /** Starts a stopped session on a new conversation; greyed out while it runs, shown once it has a conversation. */
    private final JButton fresh = EditorPanel.iconButton();
    /**
     * The run's start and ETA in UTC, then elapsed time. Attention once late, purple while the checkpoint runs.
     */
    private final JLabel eta = new JLabel() {
        @Override
        public Dimension getPreferredSize() {
            final Dimension d = super.getPreferredSize();
            final Insets in = getInsets();
            final int widest = getFontMetrics(getFont()).charWidth('0') * ETA_COLUMNS + in.left + in.right;
            return new Dimension(Math.min(d.width, widest), d.height);
        }
    };
    /** The ETA's card, the card a panel's tab and a session's row show, in place of a tooltip. */
    private final TabCard card = new TabCard();
    private final JButton model = EditorPanel.chip();
    private final JButton effort = EditorPanel.chip();
    /** How full the context is; purple once the checkpoint is due. */
    private final JLabel context = new JLabel();
    /**
     * The context under the console style, once its share of the window is known: filled to it, purple once the
     * checkpoint is due, ticked at the checkpoint threshold (record 151).
     */
    private final Gauge contextGauge = new Gauge("CTX");
    /**
     * Sends the session's checkpoint command, and nothing after it; beside the context, which makes it due; shown while
     * the session has one. Its icon is drawn from grey to purple by the context's share of the threshold.
     */
    private final JButton reflect = EditorPanel.iconButton();
    /** Reflect's bookmark, drawn the share of the way to the checkpoint's purple that the context has filled. */
    private final BlendIcon reflectIcon = new BlendIcon("checkpoint", Theme.THINKING);
    /** Sends {@code /compact} to the session, starting it first when it is stopped. */
    private final JButton compact = EditorPanel.iconButton();
    /** Sends {@code /clear} to the session, started first when stopped, which goes on in a new conversation. */
    private final JButton clear = EditorPanel.iconButton();
    /**
     * Wrap up, beside Clear (Miguel, 2026-11-30): clears the conversation and the panel's editor, then, once the
     * {@code /clear} turn has ended, stops the session and closes the panel; the four clicks he made by hand.
     */
    private final JButton wrapUp = EditorPanel.iconButton();
    /** The wrap-ups waiting for their {@code /clear} to end, by session; every window's bar shares them. */
    private final Map<String, WrapUp> wrapping;
    /** Closes the tabs' and the session rows' card, so one card shows at a time; the shell's. */
    private Runnable othersCard = () -> { };
    /** Empties a panel's editor; the workspace's. */
    private Consumer<PanelId> clearPanel = _ -> {
    };
    /**
     * The blink's phase: while Reflect blinks, the shell's one-second tick turns this over and the bookmark is drawn
     * grey on every other tick; false while it does not blink.
     */
    private boolean dim;
    /** Opens the session dialog on a new session with the name given; the shell's. */
    private Consumer<String> newSession = _ -> {
    };
    /** The checkpoint threshold, in percent of the context window, as the window's setting has it (record 129). */
    private IntSupplier threshold = () -> Reflection.DEFAULT_PERCENT;
    private PanelState panel;
    private AppState state;
    /** What the bar was last drawn from; null before the first draw. */
    private Slices drawn;

    public SessionBar(final IntentSink intents) {
        this(intents, new HashMap<>());
    }

    /** A floating window's: a wrap-up begun in one window ends whichever window its panel is in by then. */
    public SessionBar(final IntentSink intents, final SessionBar main) {
        this(intents, main.wrapping);
    }

    private SessionBar(final IntentSink intents, final Map<String, WrapUp> wrapping) {
        this.intents = intents;
        this.wrapping = wrapping;
        root.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0,
                Theme.CARD_BORDER),
                BorderFactory.createEmptyBorder(3, Theme.PAD, 3, Theme.PAD)));
        root.setName("session bar");
        session.getAccessibleContext().setAccessibleName("Session");
        toggle.getAccessibleContext().setAccessibleName("Start or stop the session");
        fresh.setIcon(Icons.get("fresh"));
        fresh.getAccessibleContext().setAccessibleName("Start a new conversation");
        model.getAccessibleContext().setAccessibleName("Model");
        effort.getAccessibleContext().setAccessibleName("Effort");
        model.setForeground(Theme.MUTED);
        effort.setForeground(Theme.MUTED);
        context.getAccessibleContext().setAccessibleName("Context");
        reflect.setIcon(reflectIcon);
        reflect.getAccessibleContext().setAccessibleName("Reflect");
        compact.setIcon(Icons.get("compact"));
        compact.getAccessibleContext().setAccessibleName("Compact the conversation");
        compact.setToolTipText(SessionRow.COMPACT_TIP);
        clear.setIcon(Icons.get("clear-conversation"));
        clear.getAccessibleContext().setAccessibleName("Clear the conversation");
        wrapUp.setIcon(Icons.get("close"));
        wrapUp.getAccessibleContext().setAccessibleName("Wrap up");
        wrapUp.setToolTipText(WRAP_UP_TIP);
        // on a narrow window the ETA gives way first, then the chip's name, each ending in "…"; the buttons stay whole,
        // and a longer ETA while the session runs moves none of them
        final JPanel left = new JPanel(new ShrinkingRow(2, 64, Set.of(session, eta)));
        left.add(session);
        left.add(toggle);
        left.add(fresh);
        left.add(eta);
        eta.setBorder(BorderFactory.createEmptyBorder(0, Theme.PAD, 0, 0));
        eta.getAccessibleContext().setAccessibleName("ETA");
        eta.setForeground(Theme.MUTED);
        cardOnRest(eta, ETA_CARD);
        // centred on the chip's line, as the left's row is; Reflect right after the context that makes it due
        final JPanel right = new JPanel(new ShrinkingRow(2, 0, Set.of()));
        right.add(model);
        right.add(effort);
        right.add(context);
        right.add(contextGauge);
        right.add(reflect);
        right.add(compact);
        right.add(clear);
        right.add(wrapUp);
        context.setBorder(BorderFactory.createEmptyBorder(0, Theme.PAD, 0, 0));
        contextGauge.setBorder(BorderFactory.createEmptyBorder(0, Theme.PAD, 0, 0));
        contextGauge.setVisible(false);
        root.add(left, BorderLayout.CENTER);
        root.add(right, BorderLayout.EAST);

        session.addActionListener(_ -> sessionMenu().show(session, 0, session.getHeight()));
        model.addActionListener(_ -> modelMenu().show(model, 0, model.getHeight()));
        effort.addActionListener(_ -> effortMenu().show(effort, 0, effort.getHeight()));
        // the panel as rendered last: the session it shows is the one they act on
        toggle.addActionListener(_ -> shown().ifPresent(x -> intents.dispatch(x.status().isUsable()
                ? new Intent.StopSession(x.name()) : new Intent.StartSession(x.name()))));
        fresh.addActionListener(_ -> shown().ifPresent(x -> intents.dispatch(new Intent.StartFresh(x.name()))));
        reflect.addActionListener(_ -> shown().ifPresent(x -> intents.dispatch(reflectIntent(x))));
        compact.addActionListener(_ -> shown().ifPresent(x -> intents.dispatch(compactIntent(x))));
        clear.addActionListener(_ -> shown().ifPresent(x -> intents.dispatch(clearIntent(x))));
        wrapUp.addActionListener(_ -> wrapUp());
        // the console style shows the context as a gauge, in the tint: drawn again on another theme while in a window,
        // whose close stops it
        SidebarLook.whileShown(root, () -> {
            if (state != null) {
                render(state);
            }
        });
    }

    /**
     * What the session does, for the status bar's work rows: "  Bash · turn 12 s" while a turn runs, what it does now
     * and how long the whole turn has taken; "  waiting on …" while background work runs. While the checkpoint runs,
     * what it does and how to leave it: "  checkpoint · compacting · 12 s · Stop to carry on".
     */
    public static String doingText(final SessionState ss) {
        if (ss.isCheckpointing()) {
            final long sinceMillis = ss.turnStartedMillis();
            final String elapsed = sinceMillis > 0
                    ? " · " + Labels.elapsed(System.currentTimeMillis() - sinceMillis) : "";
            return "  checkpoint · " + TabStatus.working(ss) + elapsed + " · " + LOCKED_HINT;
        }
        if (ss.isWaiting()) {
            final long sinceMillis = ss.waitingSinceMillis();
            return "  " + TabStatus.waiting(ss)
                    + (sinceMillis > 0 ? " · " + Labels.elapsed(System.currentTimeMillis() - sinceMillis) : "");
        }
        if (!ss.isBusy()) {
            return "";
        }
        final String what = TabStatus.working(ss);
        final long sinceMillis = ss.turnStartedMillis();
        final int queued = ss.pendingTurns() - 1;
        return "  " + what + (sinceMillis > 0
                ? " · turn " + Labels.elapsed(System.currentTimeMillis() - sinceMillis) : "")
                + (queued > 0 ? " · " + queued + " queued" : "");
    }

    /** The fresh-start button works while the session is stopped and has a conversation to leave behind. */
    public static boolean showsFresh(final SessionState ss) {
        return !ss.status().isUsable() && ss.status() != Status.CLOSING && !ss.spec().claudeSessionId().isEmpty();
    }

    /**
     * Whether Start a new conversation can run, wherever offered: the session bar, the session's menu, the group
     * menu and the palette; as {@link #showsFresh}, and not while the session runs its checkpoint (record 130).
     */
    public static boolean canStartFresh(final SessionState ss) {
        return showsFresh(ss) && !ss.isCheckpointing();
    }

    /** Reflect shows for a session with a checkpoint command: on the session bar, the session's menu, the palette. */
    public static boolean showsReflect(final SessionState ss) {
        return !ss.spec().checkpoint().isEmpty();
    }

    /**
     * Whether Reflect can run, the same on the session bar, the session's menu and the palette: the session has a
     * checkpoint command, is not stopping, which the reducer refuses, and does not run its checkpoint already (record
     * 130). A stopped session takes it: it starts, then the command is sent, as a prompt would be.
     */
    public static boolean canReflect(final SessionState ss) {
        return showsReflect(ss) && ss.status() != Status.CLOSING && !ss.isCheckpointing();
    }

    /** Whether Start can run, wherever offered: a session not running and not stopping, which the reducer refuses. */
    public static boolean canStart(final SessionState ss) {
        return !ss.status().isUsable() && ss.status() != Status.CLOSING;
    }

    /**
     * Whether Compact can run, wherever offered: a session not stopping, which the reducer refuses, and not while its
     * checkpoint runs (record 130). A stopped session takes it, as Reflect: it starts, then the command is sent.
     */
    public static boolean canCompact(final SessionState ss) {
        return ss.status() != Status.CLOSING && !ss.isCheckpointing();
    }

    /** Whether Clear can run, wherever it is offered: as Compact; a stopped session starts, then clears. */
    public static boolean canClear(final SessionState ss) {
        return canCompact(ss);
    }

    /**
     * What Reflect dispatches: the session's checkpoint command, alone, which the reducer marks as the checkpoint sent
     * and runs locked until its turn ends; no compaction follows, Compact is beside it.
     */
    public static Intent reflectIntent(final SessionState ss) {
        return new Intent.SessionCommand(ss.name(), ss.spec().checkpoint());
    }

    /** What Compact dispatches: {@code /compact} to the session. */
    public static Intent compactIntent(final SessionState ss) {
        return new Intent.SessionCommand(ss.name(), SessionSpec.COMPACT_COMMAND);
    }

    /** What Clear dispatches: {@code /clear} to the session, whose new conversation the reducer then follows. */
    public static Intent clearIntent(final SessionState ss) {
        return new Intent.SessionCommand(ss.name(), SessionSpec.CLEAR_COMMAND);
    }

    /** What Reflect sends, and whether the context has made it due. */
    public static String reflectTip(final SessionState ss) {
        final String send = "sends " + Clip.keepStart(ss.spec().checkpoint(), 40);
        return ss.reflection().due() ? "Reflect, due: the context passed the checkpoint threshold; " + send
                : "Reflect: " + send;
    }

    /** What Clear sends and what it leaves; that a stopped session starts for it. */
    public static String clearTip(final SessionState ss) {
        final String tip = "Clear the conversation: sends " + SessionSpec.CLEAR_COMMAND
                + "; the session goes on in a new one";
        return ss.status().isUsable() ? tip : tip + "; the session starts first";
    }

    /** The icon a menu shows for Reflect: grey; purple once due, the context past the threshold since the last. */
    public static String reflectIconName(final SessionState ss) {
        return ss.reflection().due() ? "checkpoint-due" : "checkpoint";
    }

    public JComponent component() {
        return root;
    }

    /** What closes the tabs' and the session rows' card when the bar's opens. */
    public void onCard(final Runnable closeOthers) {
        othersCard = closeOthers;
    }

    /** What Wrap up calls to empty the panel's editor. */
    public void onClearPanel(final Consumer<PanelId> clear) {
        clearPanel = clear;
    }

    /** What "New session ‹title›…" opens: the session dialog with the name filled in. */
    public void onNewSession(final Consumer<String> open) {
        newSession = open;
    }

    /**
     * Wrap up on the session of the panel rendered last, as its button and the palette do: empties the panel's editor
     * and sends {@code /clear}; the session stops and the panel closes once the clear has taken.
     */
    public void wrapUp() {
        shown().ifPresent(x -> {
            final Intent clearing = clearIntent(x);
            // a /clear the reducer would refuse never ends, so it never starts a wrap-up
            if (Reducer.refusal(state, clearing).isPresent()) {
                return;
            }
            wrapping.put(x.name(), new WrapUp(x.name(), panel.id(), x.spec().claudeSessionId()));
            clearPanel.accept(panel.id());
            intents.dispatch(clearing);
        });
    }

    /** Whether Wrap up can run on the session of the panel rendered last: its button's enablement. */
    public boolean canWrapUp() {
        return shown().filter(this::canWrapUp).isPresent();
    }

    /** Shows the focused panel's session; draws nothing while all it reads is as last drawn. */
    public void render(final AppState s) {
        state = s;
        panel = s.focusedPanel();
        finishWrapUps(s);
        refreshCard();
        final Optional<SessionState> x = shown();
        final Slices now = new Slices(panel, x.orElse(null), wrapping.get(panel.session()), threshold.getAsInt(),
                Theme.style(),
                Theme.tint());
        if (!now.same(drawn)) {
            draw(x);
            drawn = now;
        }
    }

    /**
     * Refreshes what changes with time alone: the ETA's elapsed time, lateness and report age, the open card, and
     * Reflect's blink, which turns over at each call (the shell's one-second tick).
     */
    public void tick() {
        shown().ifPresent(ss -> {
            showEta(ss);
            refreshCard();
            final int percent = threshold.getAsInt();
            if (blinks(ss, percent) || dim) {
                dim = !dim;
                shade(ss, percent);
            }
        });
    }

    /** Where the checkpoint threshold is read, in percent of the context window; the shell's setting. */
    public void checkpointThreshold(final IntSupplier percent) {
        threshold = percent;
    }

    /** The shown session's models, its own checked, as in the sidebar's menu; a choice applies now and is saved. */
    JPopupMenu modelMenu() {
        return choices(s -> SessionsSidebar.modelItems(s, intents));
    }

    /** The shown session's efforts, as the sidebar's menu has them. */
    JPopupMenu effortMenu() {
        return choices(s -> SessionsSidebar.effortItems(s, intents));
    }

    /**
     * The session chip's menu, by the panel's kind (record 88). A session's own panel names itself as such: the two are
     * one, removed together. A document attached to a session detaches from it; one attached to none lists the sessions
     * to attach to. A panel of comando's own without a session offers a new session with its name, and lists the
     * sessions, whose own panels a choice brings forward.
     */
    JPopupMenu sessionMenu() {
        final JPopupMenu m = new JPopupMenu();
        if (!panel.session().isEmpty()) {
            if (panel.document()) {
                final JMenuItem detach = new JMenuItem(Plain.text("Detach from " + panel.session()),
                        Icons.get("close"));
                detach.setToolTipText("The document stays open; its selection no longer runs in the session");
                detach.addActionListener(_ -> intents.dispatch(new Intent.BindSession(panel.id(), "")));
                m.add(detach);
            } else {
                m.add(new JMenuItem(Plain.text(panel.session() + "'s own panel: removing either removes both"),
                        Icons.get("info"))).setEnabled(false);
            }
            return m;
        }
        if (!panel.document()) {
            final JMenuItem create = new JMenuItem(Plain.text("New session " + panel.title() + "…"), Icons.get("add"));
            create.setToolTipText("A session with this panel's name, this panel its own");
            final String title = panel.title();
            create.addActionListener(_ -> newSession.accept(title));
            m.add(create);
            if (!state.sessions().isEmpty()) {
                m.addSeparator();
            }
        }
        final PanelState p = panel;
        for (final SessionState x : state.sessions()) {
            final String verb = p.document() ? "Attach to " : "Open ";
            final JMenuItem item = new JMenuItem(Plain.text(verb + x.name() + "  "
                    + Labels.shortPath(x.spec().workDir())), Icons.get("claude"));
            item.addActionListener(_ -> intents.dispatch(p.document() ? new Intent.BindSession(p.id(), x.name())
                    : new Intent.OpenSession(x.name(), p.id(), PanelId.random())));
            m.add(item);
        }
        if (state.sessions().isEmpty() && p.document()) {
            m.add(new JMenuItem("No sessions; New session… or Import stored conversations… in the Sessions tab's "
                    + "menu adds one", Icons.get("info"))).setEnabled(false);
        }
        return m;
    }

    /**
     * The session chip: its name, then the branch of what it works on with that repository's short name, else the
     * branch of its working folder; these change only when the session or its work does; shown as text.
     */
    static String chipText(final SessionState ss) {
        final SessionSubject subject = ss.subject();
        if (subject.isKnown()) {
            final String path = subject.repository();
            final String repository = path.substring(path.lastIndexOf(File.separatorChar) + 1);
            final String branch = subject.branch().isEmpty() ? "" : "  ⎇ " + subject.branch();
            return Plain.text(ss.name() + branch + " · " + repository);
        }
        return Plain.text(ss.name() + (ss.branch().isEmpty() ? "" : "  ⎇ " + ss.branch()));
    }

    /** The state the chip's icon shows, in words, for its tooltip. */
    static String stateText(final SessionState ss) {
        return switch (ss.status()) {
            case OPEN -> "Running";
            case OPENING -> "Starting";
            case CLOSING -> "Stopping";
            case FAILED -> "Failed";
            case CLOSED -> "Stopped";
        };
    }

    /**
     * The ETA's card shows the run's start, delivery time, elapsed time and timing source.
     * It also shows the run's step, goal and timebox, and what the session does now (the turn,
     * its queue, the background work it waits on, how to leave its checkpoint); the time now. All in UTC.
     */
    static CardText etaCard(final SessionState ss, final long nowMillis) {
        final SessionEta e = ss.eta();
        final SessionEta.Run r = e.run();
        final List<CardFacts.Fact> facts = new ArrayList<>();
        if (r.exists()) {
            facts.add(new CardFacts.Fact("Run", r.source() == SessionEta.Run.Source.DEFAULT ? "turn" : "task"));
            facts.add(new CardFacts.Fact("Started", utcTime(r.startedMillis(), nowMillis)));
            final long deliveryMillis = deliveryMillis(e);
            if (deliveryMillis > 0L) {
                final String label = deliverySource(e) == SessionEta.Run.Source.BOX ? "Due" : "ETA";
                facts.add(new CardFacts.Fact(label, r.running() ? due(deliveryMillis, nowMillis)
                        : utcTime(deliveryMillis, nowMillis) + ", " + doneText(r.endedMillis(), deliveryMillis)));
            }
            facts.add(new CardFacts.Fact(r.running() ? "Elapsed" : "Took", elapsed(r, nowMillis)));
            facts.add(new CardFacts.Fact("Timing from", deliveryFrom(e)));
        } else {
            facts.add(new CardFacts.Fact("Run", "none yet"));
        }
        // A default turn can report its own step, but a retained goal or timebox belongs to the previous task.
        if (!r.exists() || r.source() != SessionEta.Run.Source.DEFAULT
                || (!e.hasTask() && e.setAtMillis() >= r.startedMillis())) {
            if (e.stepAtMillis() > 0L) {
                facts.add(new CardFacts.Fact("Step", e.step() + " · due " + due(e.stepAtMillis(), nowMillis)));
            }
            if (e.goalAtMillis() > 0L) {
                facts.add(new CardFacts.Fact("Goal", e.goal()));
            }
            if (e.boxMinutes() > 0) {
                final long endsMillis = e.boxGivenAtMillis() + e.boxMinutes() * MINUTE_MILLIS;
                final String end = r.running() ? due(endsMillis, nowMillis) : utcTime(endsMillis, nowMillis);
                facts.add(new CardFacts.Fact("Timebox", e.boxMinutes() + " min, given at "
                        + utcTime(e.boxGivenAtMillis(), nowMillis) + " · ends " + end));
            }
        }
        if (ss.isCheckpointing()) {
            facts.add(new CardFacts.Fact("Doing", "checkpoint · " + TabStatus.working(ss)));
            facts.add(new CardFacts.Fact("To carry on", LOCKED_HINT));
        } else if (ss.isBusy()) {
            facts.add(new CardFacts.Fact("Doing", TabStatus.working(ss)));
            if (ss.turnStartedMillis() > 0L) {
                facts.add(new CardFacts.Fact("Turn started", utcTime(ss.turnStartedMillis(), nowMillis) + ", "
                        + Labels.elapsed(nowMillis - ss.turnStartedMillis()) + " ago"));
            }
            if (ss.pendingTurns() > 1) {
                facts.add(new CardFacts.Fact("Queued",
                        (ss.pendingTurns() - 1) + " prompt" + (ss.pendingTurns() > 2 ? "s" : "")));
            }
        } else if (ss.isWaiting()) {
            facts.add(new CardFacts.Fact("Waiting on", ss.waitingFor()));
            if (ss.waitingSinceMillis() > 0L) {
                facts.add(new CardFacts.Fact("Since", utcTime(ss.waitingSinceMillis(), nowMillis) + ", "
                        + Labels.elapsed(nowMillis - ss.waitingSinceMillis()) + " ago"));
            }
        }
        facts.add(new CardFacts.Fact("Now", utcTime(nowMillis, nowMillis)));
        return new CardText(new CardFacts("ETA · " + ss.name(), facts), "What it means",
                "The run is the task the session declared, else the turn under way, else the last one. The bar shows "
                        + "the latest delivery estimate or the timebox when that is all the session has. The default "
                        + "estimate (~) uses the median of the session's last turns. When a timeboxed run ends, "
                        + "the bar shows its recorded deadline. Times are in UTC. The line turns gold past the time "
                        + "it shows and purple during a checkpoint.");
    }

    /**
     * The UTC start, latest delivery estimate and elapsed time. In a timebox the goal supplies the delivery
     * estimate while the run is active. After the run ends, elapsed time freezes.
     */
    static String hudText(final SessionEta e, final long nowMillis) {
        final SessionEta.Run r = e.run();
        if (!r.exists()) {
            return "no run yet";
        }
        final long deliveryMillis = deliveryMillis(e);
        final String deliveryLabel = switch (deliverySource(e)) {
            case BOX -> "Due ";
            case ESTIMATE -> "ETA ";
            case DEFAULT -> "ETA ~";
        };
        return "Started " + utcMinute(r.startedMillis(), nowMillis)
                + HUD_SEPARATOR + deliveryLabel + (deliveryMillis > 0L ? utcMinute(deliveryMillis, nowMillis) : "–")
                + HUD_SEPARATOR + (r.running() ? "Elapsed " : "Took ") + elapsed(r, nowMillis);
    }

    /** The bar's line: {@link #hudText}, then, while the checkpoint runs, "▸ checkpoint · Stop to carry on". */
    static String lineText(final SessionState ss, final long nowMillis) {
        final String hint = ss.isCheckpointing() ? HUD_SEPARATOR + "checkpoint · " + LOCKED_HINT : "";
        return hudText(ss.eta(), nowMillis) + hint;
    }

    /** The line's colour: purple while the checkpoint runs, else attention while the run is late, else muted. */
    static Color lineColour(final SessionState ss, final long nowMillis) {
        if (ss.isCheckpointing()) {
            return Theme.THINKING;
        }
        final long deliveryMillis = deliveryMillis(ss.eta());
        return ss.eta().run().running() && deliveryMillis > 0L && nowMillis > deliveryMillis
                ? Theme.ATTENTION : Theme.MUTED;
    }

    /** "ctx 412k (41%)" once a turn has reported the context, "ctx –" before; no cost. */
    static String contextText(final SessionState ss) {
        if (ss.contextTokens() <= 0) {
            return "ctx –";
        }
        final String share = SessionRow.contextText(ss);
        return "ctx " + Labels.tokens(ss.contextTokens()) + (share.isEmpty() ? "" : " (" + share + ")");
    }

    /**
     * How full the context is and how it relates to Reflect beside it, which falls due at {@code percent} of the
     * context window.
     */
    static String contextTip(final SessionState ss, final boolean due, final int percent) {
        final String threshold = percent + "%";
        final String used = ss.contextTokens() <= 0 ? "Context: unknown until a turn ends"
                : "Context: " + SessionRow.contextText(ss) + " (" + Labels.tokens(ss.contextTokens())
                + (ss.contextWindow() > 0 ? " of " + Labels.tokens(ss.contextWindow()) : "") + " tokens)";
        if (!showsReflect(ss)) {
            return used;
        }
        return used + (due ? "; past " + threshold + ", Reflect beside it is due"
                : "; Reflect beside it falls due at " + threshold);
    }

    /**
     * How far Reflect's bookmark is drawn from grey to purple: the context's share of the threshold, {@code percent} of
     * the window, at most 1; 0 while the context or its window is unknown.
     */
    static double reflectShare(final SessionState ss, final int percent) {
        if (ss.contextTokens() <= 0L || ss.contextWindow() <= 0L || percent <= 0) {
            return 0.0;
        }
        return Math.clamp(ss.contextTokens() * 100.0 / ((double) percent * ss.contextWindow()), 0.0, 1.0);
    }

    /**
     * Whether Reflect blinks, as {@link Reflection#blinks} has it: due, or the context within
     * {@link Reflection#BLINK_POINTS} of the threshold, {@code percent} of the window, and the checkpoint command not
     * sent since it last came into that band.
     */
    static boolean blinks(final SessionState ss, final int percent) {
        return showsReflect(ss) && ss.reflection().blinks(ss.contextTokens(), ss.contextWindow(), percent);
    }

    private static String deliveryFrom(final SessionEta e) {
        final long spanMinutes = minutesUp(deliveryMillis(e) - e.run().startedMillis());
        return switch (deliverySource(e)) {
            case BOX -> "timebox " + spanMinutes + " min";
            case ESTIMATE -> "session estimate, " + spanMinutes + " min";
            case DEFAULT -> "default " + spanMinutes + " min: the median of the session's last turns, 5 min before any";
        };
    }

    /** "12:40:00 UTC, 8 min left", or "12:40:00 UTC, 3 min late" once it has passed. */
    private static String due(final long atMillis, final long nowMillis) {
        final long leftMillis = atMillis - nowMillis;
        return utcTime(atMillis, nowMillis) + ", " + minutesUp(Math.abs(leftMillis)) + " min "
                + (leftMillis < 0L ? "late" : "left");
    }

    private static String utcTime(final long millis, final long nowMillis) {
        final Instant at = Instant.ofEpochMilli(millis);
        final LocalDate today = LocalDate.ofInstant(Instant.ofEpochMilli(nowMillis), ZoneOffset.UTC);
        final DateTimeFormatter format = LocalDate.ofInstant(at, ZoneOffset.UTC).equals(today)
                ? UTC_SECONDS : UTC_DATED_SECONDS;
        return format.format(at) + " UTC";
    }

    private static long deliveryMillis(final SessionEta e) {
        return deliverySource(e) == e.run().source() ? e.run().deadlineMillis() : e.goalAtMillis();
    }

    /** The goal supplies the live forecast while a timebox runs. Its recorded deadline stands at completion. */
    private static SessionEta.Run.Source deliverySource(final SessionEta e) {
        final SessionEta.Run run = e.run();
        return run.source() == SessionEta.Run.Source.BOX && run.running() && e.goalAtMillis() > 0L
                ? SessionEta.Run.Source.ESTIMATE : run.source();
    }

    private static String elapsed(final SessionEta.Run r, final long nowMillis) {
        return Labels.elapsed((r.running() ? nowMillis : r.endedMillis()) - r.startedMillis());
    }

    /**
     * How an ended run met its deadline: "done, on time" within a minute either way, else "done, 3 min late" or "done,
     * 1 min early", in whole minutes, so the minute after "on time" reads 1.
     */
    private static String doneText(final long endedMillis, final long deliveryMillis) {
        final long overMillis = endedMillis - deliveryMillis;
        if (Math.abs(overMillis) < MINUTE_MILLIS) {
            return "done, on time";
        }
        return "done, " + Math.abs(overMillis) / MINUTE_MILLIS + " min " + (overMillis < 0L ? "early" : "late");
    }

    /** "16:02 UTC", including the date when the time falls on a different UTC day. */
    private static String utcMinute(final long millis, final long nowMillis) {
        return Labels.startedAt(millis, nowMillis);
    }

    /** Whole minutes in {@code millis}, rounded up. */
    private static long minutesUp(final long millis) {
        return (millis + MINUTE_MILLIS - 1L) / MINUTE_MILLIS;
    }

    /** The session of the panel rendered last, if it has one. */
    private Optional<SessionState> shown() {
        return state == null || panel.session().isEmpty() ? Optional.empty() : state.session(panel.session());
    }

    /** The items of the session shown, as the sidebar makes them. */
    private JPopupMenu choices(final Function<SessionState, List<JMenuItem>> items) {
        final JPopupMenu m = new JPopupMenu();
        shown().ifPresent(s -> items.apply(s).forEach(m::add));
        return m;
    }

    private void draw(final Optional<SessionState> x) {
        if (x.isEmpty()) {
            session.setIcon(Icons.get("claude-off"));
            session.setText("no session ▾");
            session.setToolTipText("Bind a session");
            session.setEnabled(true); // off if the session shown before ran its checkpoint
            for (final JComponent c : new JComponent[]{toggle, fresh, eta, model, effort, context, contextGauge,
                    reflect, compact, clear, wrapUp}) {
                c.setVisible(false);
            }
            return;
        }
        final SessionState ss = x.get();
        // the session runs its checkpoint: every control but the plug, which stops it, waits until it ends (record 130)
        final boolean free = !ss.isCheckpointing();
        session.setEnabled(free);
        session.setIcon(Icons.get(SessionIcons.of(ss)));
        session.setText(chipText(ss));
        session.setToolTipText(stateText(ss) + " · " + Labels.shortPath(ss.spec().workDir())
                + (ss.error().isEmpty() ? "" : " · " + ss.error()));
        toggle.setVisible(true);
        // the plug, as on the session's row in the sidebar: green while running, grey while not; a ▶ here would read as
        // Run
        toggle.setIcon(Icons.get(ss.status().isUsable() ? "plug" : "unplug"));
        toggle.setToolTipText(ss.status().isUsable() ? "Running; click to stop the session"
                : "Stopped; click to start it");
        // shown while the session has a conversation to leave behind; a fresh start clears it, which hides the button
        // until the new conversation's id arrives; usable while stopped
        fresh.setVisible(!ss.spec().claudeSessionId().isEmpty());
        fresh.setEnabled(canStartFresh(ss));
        fresh.setToolTipText(showsFresh(ss) ? SessionRow.freshTip(ss)
                : "Start a new conversation; stop the session first");
        showEta(ss);
        model.setVisible(true);
        model.setEnabled(free);
        model.setText(SessionRow.modelName(ss) + " ▾");
        model.setToolTipText(SessionRow.modelTip(ss));
        effort.setVisible(true);
        effort.setEnabled(free);
        effort.setText(SessionRow.effortName(ss) + " ▾");
        effort.setToolTipText(SessionRow.effortTip(ss));
        final boolean due = ss.reflection().due() && showsReflect(ss);
        final int percent = threshold.getAsInt();
        // a gauge shows a share it knows: before a turn reports the context, or without its window, the label stays
        final boolean gauge = Theme.style() == Style.CONSOLE && !SessionRow.contextText(ss).isEmpty();
        context.setVisible(!gauge);
        context.setText(contextText(ss));
        context.setForeground(due ? Theme.THINKING : Theme.MUTED);
        context.setToolTipText(contextTip(ss, due, percent));
        contextGauge.setVisible(gauge);
        if (gauge) {
            contextGauge.show((int) Math.min(100L, ss.contextTokens() * 100L / ss.contextWindow()),
                    due ? Theme.THINKING : Theme.tint().body);
            contextGauge.tick(showsReflect(ss) ? OptionalInt.of(percent) : OptionalInt.empty());
            contextGauge.setToolTipText(context.getToolTipText());
        }
        reflect.setVisible(showsReflect(ss));
        reflect.setEnabled(canReflect(ss));
        reflect.setToolTipText(reflectTip(ss));
        shade(ss, percent);
        compact.setVisible(true);
        compact.setEnabled(canCompact(ss));
        clear.setVisible(true);
        clear.setEnabled(canClear(ss));
        clear.setToolTipText(clearTip(ss));
        wrapUp.setVisible(true);
        wrapUp.setEnabled(canWrapUp(ss));
    }

    /** As Clear, and not while a wrap-up of the same session waits for its {@code /clear}. */
    private boolean canWrapUp(final SessionState ss) {
        return canClear(ss) && !wrapping.containsKey(ss.name());
    }

    /**
     * Ends each wrap-up once its {@code /clear} has taken: the session is idle on a conversation other than the one
     * it had at the click, as {@code /clear} starts a new one; then the session stops and its panel closes. Read from
     * the state, not from a turn seen running, as renders coalesce. A session removed, stopped or failed, or a clear
     * that failed, drops the wrap-up with nothing stopped or closed.
     */
    private void finishWrapUps(final AppState s) {
        List.copyOf(wrapping.values()).forEach(w -> finish(w, s.session(w.session()).orElse(null)));
    }

    private void finish(final WrapUp w, final SessionState x) {
        if (x == null) {
            wrapping.remove(w.session());
            return;
        }
        if (x.isBusy() || x.status() == Status.OPENING) {
            return;
        }
        if (!x.status().isUsable() || !x.lastTurnError().isEmpty()) {
            wrapping.remove(w.session());
        } else if (!x.spec().claudeSessionId().equals(w.conversation())) {
            wrapping.remove(w.session());
            intents.dispatch(new Intent.StopSession(w.session()));
            intents.dispatch(new Intent.ClosePanel(w.panel()));
        }
    }

    /**
     * Draws Reflect's bookmark at the context's share of the threshold, grey in the dim half of a blink; a session that
     * stops blinking is drawn lit again at once, not left grey until the next tick.
     */
    private void shade(final SessionState ss, final int percent) {
        if (!blinks(ss, percent)) {
            dim = false;
        }
        reflectIcon.share(dim ? 0.0 : reflectShare(ss, percent));
        reflect.repaint();
    }

    /** The ETA label: always shown for a session, its colour as {@link #lineColour} has it. */
    private void showEta(final SessionState ss) {
        final long nowMillis = System.currentTimeMillis();
        eta.setVisible(true);
        eta.setText(lineText(ss, nowMillis));
        eta.setForeground(lineColour(ss, nowMillis));
    }

    /**
     * {@code label}'s card once the pointer rests on it for {@link SessionsSidebar#FOLLOW_MILLIS}, as a session row's;
     * it closes when the pointer leaves for anywhere but the card.
     */
    private void cardOnRest(final JLabel label, final String key) {
        final Debouncer rest = new Debouncer(SessionsSidebar.FOLLOW_MILLIS, () -> {
            if (label.isShowing()) {
                othersCard.run();
                cardText(key).ifPresent(c ->
                        card.showOther(key, label, new Rectangle(0, 0, label.getWidth(), label.getHeight()), -1,
                        c.head(), c.heading(), c.text()));
            }
        });
        label.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(final MouseEvent e) {
                if (key.equals(card.shown())) {
                    card.stay();
                } else {
                    rest.request();
                }
            }

            @Override
            public void mouseExited(final MouseEvent e) {
                rest.stop();
                card.left();
            }
        });
    }

    /** What the card {@code key} says of the session shown now; empty without one. */
    private Optional<CardText> cardText(final String key) {
        final long nowMillis = System.currentTimeMillis();
        return key.equals(ETA_CARD) ? shown().map(ss -> etaCard(ss, nowMillis)) : Optional.empty();
    }

    /** The card shown, its facts again: the times in it move with the shell's tick; one with nothing to say closes. */
    private void refreshCard() {
        final String key = card.shown();
        if (ETA_CARD.equals(key)) {
            cardText(key).ifPresentOrElse(c -> card.updateOther(c.head(), c.heading(), c.text()), card::hide);
        }
    }

    /** All the bar draws from: the focused panel, its session or null, a wrap-up waiting or null, and the settings. */
    private record Slices(
            PanelState panel,
            SessionState session,
            WrapUp wrapping,
            int threshold,
            Style style,
            Tint tint
    ) {
        /** Whether each part is the same instance in {@code o}: the state keeps the instance of a part left alone. */
        boolean same(final Slices o) {
            return o != null && panel == o.panel && session == o.session && wrapping == o.wrapping
                    && threshold == o.threshold && style == o.style && tint == o.tint;
        }
    }

    /** What a card says: its title and facts, then under {@code heading} the {@code text}. */
    record CardText(CardFacts head, String heading, String text) {
    }

    /** A wrap-up under way: the session, its panel, and the conversation it had at the click. */
    private record WrapUp(String session, PanelId panel, String conversation) {
    }
}
