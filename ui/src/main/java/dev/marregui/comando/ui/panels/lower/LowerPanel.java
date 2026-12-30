package dev.marregui.comando.ui.panels.lower;

import java.awt.Component;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.swing.JComponent;
import javax.swing.JTabbedPane;
import javax.swing.SwingUtilities;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.ui.contract.WidgetContext;
import dev.marregui.comando.ui.contract.WidgetRegistry;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.overlay.LockVeil;
import dev.marregui.comando.ui.kit.theme.BracketBorder;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.panels.views.ViewTabs;
import dev.marregui.comando.ui.widgets.approval.ApprovalInbox;
import dev.marregui.comando.ui.widgets.transcript.TranscriptView;
import dev.marregui.comando.ui.widgets.transcript.TranscriptWidget;

/**
 * The lower panel: Session (the focused panel's transcript), Approvals (every session, the focused panel's first),
 * Terminal (the focused panel's shell), Results, then one tab per view placed below. Selecting a tab updates the
 * state. Results and Session carry a dot when something new arrived while another tab was in front.
 * The palette's Clear empties the Session tab (record 104);
 * the conversation goes on, whole in Claude Code's files. A floating window has one of its own, with the four fixed
 * tabs and the main window's terminals (record 205).
 */
public final class LowerPanel {

    // the session's tabs first, then the database's results
    static final int SESSION = 0;
    static final int APPROVALS = 1;
    static final int TERMINAL = 2;
    static final int RESULTS = 3;
    /** The fixed tabs; placed views follow them. */
    static final int FIXED_TABS = 4;

    private final WidgetContext context;
    private final TranscriptRegistry transcripts;
    private final JTabbedPane tabs = named(new JTabbedPane(), "lower");
    private final ResultsView results;
    private final TranscriptWidget transcript;
    /**
     * Greys the Session tab while its session runs its checkpoint (record 130), and lifts while that session has a
     * card waiting, so the cards read as answerable.
     */
    private final LockVeil veil;
    private final ApprovalInbox inbox;
    private final ViewTabs views;
    private final TerminalTabs terminals;
    /** Whether the views placed below show here: in the main window only. */
    private final boolean placedViews;
    /** The transcript version the user last saw on the Session tab, by session. */
    private final Map<String, Long> seenTranscript = new HashMap<>();
    /** The run the user last saw on the Results tab, by panel: request id and status. */
    private final Map<PanelId, String> seenRun = new HashMap<>();
    private AppState state;
    private boolean rendering;
    private String transcriptSession = "";
    /** The tab in front before the last change, so the Approvals tab knows when it comes forward. EDT only. */
    private int lastSelected = SESSION;

    public LowerPanel(final WidgetContext context, final ResultRegistry results, final TranscriptRegistry transcripts,
            final WidgetRegistry registry) {
        this(context, results, transcripts, registry, new TerminalTabs(), true);
    }

    /** A floating window's, which shows {@code main}'s terminals and no placed view. */
    public LowerPanel(final WidgetContext context, final ResultRegistry results, final TranscriptRegistry transcripts,
            final WidgetRegistry registry, final LowerPanel main) {
        this(context, results, transcripts, registry, new TerminalTabs(main.terminals), false);
    }

    private LowerPanel(final WidgetContext context, final ResultRegistry results, final TranscriptRegistry transcripts,
            final WidgetRegistry registry, final TerminalTabs terminals, final boolean placedViews) {
        this.context = context;
        this.terminals = terminals;
        this.placedViews = placedViews;
        this.transcripts = transcripts;
        this.results = new ResultsView(results);
        this.transcript = new TranscriptWidget(context);
        this.veil = new LockVeil(transcript.component());
        this.inbox = new ApprovalInbox(context);
        tabs.addTab("Session", Icons.get("session"), veil.component());
        tabs.addTab("Approvals", Icons.get("check"), inbox.component());
        tabs.addTab("Terminal", Icons.get("terminal"), terminals.component());
        tabs.addTab("Results", Icons.get("table"), this.results.component());
        tabs.putClientProperty("JTabbedPane.tabType", "underlined");
        tabs.setTabLayoutPolicy(JTabbedPane.SCROLL_TAB_LAYOUT);
        // the region's frame under the console style; none, and no room, under the plain one (record 151)
        tabs.setBorder(new BracketBorder());
        views = new ViewTabs(tabs, FIXED_TABS, Placement.LOWER, registry, context);
        // no buttons at the strip's end: the theme is chosen at the top right, Clear from the palette (record 104)
        tabs.addChangeListener(_ -> {
            if (rendering) {
                return;
            }
            final int i = tabs.getSelectedIndex();
            final LowerTab tab = switch (i) {
                case RESULTS -> LowerTab.RESULTS;
                case SESSION -> LowerTab.SESSION;
                case APPROVALS -> LowerTab.APPROVALS;
                case TERMINAL -> LowerTab.TERMINAL;
                default -> {
                    final long id = views.viewAt(i);
                    yield id < 0 ? null : LowerTab.view(id);
                }
            };
            if (tab != null) {
                context.intents().dispatch(new Intent.SelectLowerTab(tab));
            }
        });
        // the Approvals tab comes forward at its top, the oldest request first, however it was brought forward
        tabs.addChangeListener(_ -> {
            final int i = tabs.getSelectedIndex();
            if (i == APPROVALS && lastSelected != APPROVALS) {
                inbox.shown();
            }
            lastSelected = i;
        });
    }

    public JComponent component() {
        return tabs;
    }

    public ResultsView results() {
        return results;
    }

    public ApprovalInbox inbox() {
        return inbox;
    }

    public TerminalTabs terminals() {
        return terminals;
    }

    public TranscriptWidget transcript() {
        return transcript;
    }

    /** The component of the tab in front: a fixed tab's view or a placed view. */
    public Component selected() {
        return tabs.getSelectedComponent();
    }

    /** The placed view in front, or -1 when a fixed tab is in front. */
    public long selectedView() {
        final int i = tabs.getSelectedIndex();
        return i < FIXED_TABS ? -1 : views.viewAt(i);
    }

    /** The placed view whose tab holds {@code c}, or -1. */
    public long viewHolding(final Component c) {
        for (int i = FIXED_TABS; i < tabs.getTabCount(); i++) {
            if (SwingUtilities.isDescendingFrom(c, tabs.getComponentAt(i))) {
                return views.viewAt(i);
            }
        }
        return -1;
    }

    /** Selects the tab {@code delta} places from the one in front, wrapping around. */
    public void selectRelative(final int delta) {
        final int n = tabs.getTabCount();
        if (n > 0) {
            tabs.setSelectedIndex(Math.floorMod(tabs.getSelectedIndex() + delta, n));
        }
    }

    /** Whether the Session tab is greyed: its session runs its checkpoint and no card of it waits; for tests. */
    @TestOnly
    public boolean sessionVeiled() {
        return veil.shown();
    }

    /** The session whose transcript the Session tab shows. */
    public String transcriptSession() {
        return transcriptSession;
    }

    public void render(final AppState s) {
        rendering = true;
        try {
            final PanelState focused = s.focusedPanel();
            results.render(s.runOf(focused.id()));
            renderTranscript(focused.session());
            final String shown = focused.session();
            transcript.setWaiting(s.approvals().stream().filter(a -> a.session().equals(shown)).toList());
            transcript.setBackgroundTasks(s.session(shown).map(SessionState::tasks).orElse(List.of()));
            // read-only already; greyed with the session's other views, except while one of its cards waits for the
            // user
            final boolean checkpointing = s.session(shown).map(SessionState::isCheckpointing).orElse(false);
            veil.show(checkpointing && s.pendingApprovals(shown) == 0);
            inbox.render(new ApprovalInbox.Queue(s.approvals(), shown));
            final int pending = s.approvals().size();
            tabs.setTitleAt(APPROVALS, approvalsTitle(pending));
            tabs.setForegroundAt(APPROVALS, pending == 0 ? null : Theme.ATTENTION);
            views.render(placedViews ? s.views() : List.of());
            final int want = switch (s.lowerTab().kind()) {
                case RESULTS -> RESULTS;
                case SESSION -> SESSION;
                case APPROVALS -> APPROVALS;
                case TERMINAL -> TERMINAL;
                case VIEW -> views.indexOf(s.lowerTab().viewId());
            };
            if (want >= 0 && tabs.getSelectedIndex() != want) {
                tabs.setSelectedIndex(want);
            }
            terminals.render(s, s.lowerTab().kind() == LowerTab.Kind.TERMINAL);
            seenRun.keySet().removeIf(p -> s.panel(p).isEmpty());
            seenTranscript.keySet().removeIf(x -> !x.equals(shown) && s.session(x).isEmpty());
            markResults(s);
            markSession();
            state = s;
        } finally {
            rendering = false;
        }
    }

    /** Re-renders the Session tab; called when the shown transcript grew. */
    public void renderTranscript(final String session) {
        transcriptSession = session;
        transcript.render(session.isEmpty() ? null : new TranscriptView(session, transcripts.of(session)));
        markSession();
    }

    /**
     * Whether the Session tab can be cleared, from the palette (record 104): it shows a session's transcript, which has
     * blocks, and no turn writes more. The conversation itself goes on.
     */
    public boolean canClearTranscript() {
        final boolean busy = state != null && state.session(transcriptSession).map(SessionState::isBusy).orElse(false);
        return !transcriptSession.isEmpty() && !busy && transcripts.of(transcriptSession).size() > 0;
    }

    /** Empties the Session tab, when {@link #canClearTranscript()}. */
    public void clearTranscript() {
        if (canClearTranscript()) {
            context.intents().dispatch(new Intent.ClearTranscript(transcriptSession));
        }
    }

    /** The Approvals tab's title: the cards waiting, counted only when there are some. */
    static String approvalsTitle(final int pending) {
        return pending == 0 ? "Approvals" : "Approvals (" + pending + ")";
    }

    private static JTabbedPane named(final JTabbedPane tabs, final String name) {
        tabs.setName(name);
        return tabs;
    }

    /** A run of the focused panel that ended while Results was not in front gets a dot until Results is shown. */
    private void markResults(final AppState s) {
        final SqlRun run = s.runOf(s.focused()).orElse(null);
        final boolean showing = tabs.getSelectedIndex() == RESULTS;
        final String now = run == null ? "" : run.requestId() + ":" + run.status();
        if (showing || run == null) {
            seenRun.put(s.focused(), now);
        } else {
            seenRun.putIfAbsent(s.focused(), now); // a panel seen for the first time has nothing new
        }
        final boolean unseen = run != null && !run.status().isActive() && !now.equals(seenRun.get(s.focused()));
        title(RESULTS, "Results", unseen);
    }

    /** New transcript content while Session is not in front gets a dot until Session is shown. */
    private void markSession() {
        final Transcript t = transcriptSession.isEmpty() ? null : transcripts.of(transcriptSession);
        final long version = t == null ? 0 : t.version();
        final boolean showing = tabs.getSelectedIndex() == SESSION;
        final Long seen = seenTranscript.get(transcriptSession);
        // a version below the one seen is another transcript: a session made again under the same name
        if (showing || seen == null || version < seen) {
            seenTranscript.put(transcriptSession, version);
        }
        final boolean unseen = !showing && seen != null && version > seen;
        title(SESSION, "Session", unseen);
    }

    private void title(final int index, final String name, final boolean marked) {
        final String title = marked ? name + " ●" : name;
        if (!tabs.getTitleAt(index).equals(title)) {
            tabs.setTitleAt(index, title);
            tabs.setForegroundAt(index, marked ? Theme.tint().body : null);
        }
    }
}
