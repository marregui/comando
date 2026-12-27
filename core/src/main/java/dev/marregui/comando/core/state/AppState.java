package dev.marregui.comando.core.state;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.PanelId;

/**
 * The whole UI state as one immutable value. It holds metadata and ids only: result rows, transcripts and
 * editor text live in owned stores outside it, referenced by id. Lists are small (tens of entries), so
 * lookups scan.
 *
 * <p>Invariants the reducer keeps: at least one panel; {@code focused} names a panel; names are unique within
 * connections and within sessions; at most one run per panel; a session has at most one panel of comando's own, open
 * or closed, and any number of documents attached (record 88).</p>
 *
 * @param panelSet    the open panels, the closed ones and the focus
 * @param folders     the folders the folder tabs (Kit, Brain) show at their top level, in the user's order
 * @param tabs        the lower tab of every open panel
 * @param noticeboard the notice the status bar shows, and the recent ones
 */
public record AppState(
        PanelSet panelSet,
        List<ConnectionState> connections,
        List<SessionState> sessions,
        List<FolderRoot> folders,
        List<SqlRun> runs,
        List<Approval> approvals,
        List<ViewState> views,
        PanelTabs tabs,
        Noticeboard noticeboard,
        long nextId) {

    /** Notices kept for the history the status bar opens. */
    public static final int NOTICE_HISTORY = 50;

    public AppState {
        Objects.requireNonNull(panelSet, "panelSet");
        connections = List.copyOf(connections);
        sessions = List.copyOf(sessions);
        folders = folders == null ? List.of() : List.copyOf(folders);
        runs = List.copyOf(runs);
        approvals = List.copyOf(approvals);
        views = List.copyOf(views);
        Objects.requireNonNull(tabs, "tabs");
        Objects.requireNonNull(noticeboard, "noticeboard");
    }

    public static AppState initial(final List<PanelState> panels, final List<ConnectionState> connections,
            final List<SessionState> sessions) {
        return initial(panels, connections, sessions, List.of());
    }

    public static AppState initial(final List<PanelState> panels, final List<ConnectionState> connections,
            final List<SessionState> sessions,
                                   final List<FolderRoot> folders) {
        return new AppState(new PanelSet(panels, List.of(), panels.getFirst().id()), connections, sessions, folders,
                List.of(), List.of(), List.of(), PanelTabs.FRESH, Noticeboard.EMPTY, 1L);
    }

    /** See {@link PanelSet#open}. */
    public List<PanelState> panels() {
        return panelSet.open();
    }

    /** See {@link PanelSet#closed}. */
    public List<PanelState> closed() {
        return panelSet.closed();
    }

    /** See {@link PanelSet#focused}. */
    public PanelId focused() {
        return panelSet.focused();
    }

    /** See {@link PanelTabs#selected}. */
    public LowerTab lowerTab() {
        return tabs.selected();
    }

    /** See {@link PanelTabs#kept}. */
    public Map<String, LowerTab> panelTabs() {
        return tabs.kept();
    }

    /** See {@link Noticeboard#standing}. */
    public Notice notice() {
        return noticeboard.standing();
    }

    /** See {@link Noticeboard#history}. */
    public List<Notice> notices() {
        return noticeboard.history();
    }

    public Optional<PanelState> panel(final PanelId id) {
        return find(panels(), p -> p.id().equals(id));
    }

    public PanelState focusedPanel() {
        return panel(focused()).orElseThrow();
    }

    public Optional<ConnectionState> connection(final String name) {
        return find(connections, c -> c.name().equals(name));
    }

    public Optional<SessionState> session(final String name) {
        return find(sessions, s -> s.name().equals(name));
    }

    public Optional<SqlRun> runOf(final PanelId panel) {
        return find(runs, r -> r.panel().equals(panel));
    }

    public Optional<SqlRun> run(final long requestId) {
        return find(runs, r -> r.requestId() == requestId);
    }

    public Optional<Approval> approval(final long id) {
        return find(approvals, a -> a.id() == id);
    }

    public Optional<ViewState> view(final long id) {
        return find(views, v -> v.id() == id);
    }

    /**
     * Who created {@code session}, then who created that one, and so on up to the family's root, nearest first; the
     * user is not in it, so a session the user made has none (record 121). The walk follows every link, however deep;
     * a chain that loops ends where a name comes again, so it always ends, within the number of sessions.
     */
    public Set<String> creators(final String session) {
        final Set<String> chain = new LinkedHashSet<>();
        String at = session;
        while (true) {
            final Optional<SessionState> x = session(at);
            if (x.isEmpty() || x.get().spec().createdBy().isEmpty() || !chain.add(x.get().spec().createdBy())) {
                break;
            }
            at = x.get().spec().createdBy();
        }
        return Collections.unmodifiableSet(chain);
    }

    /**
     * The root of {@code session}'s creation family: the last of its {@link #creators}, or itself when it has none;
     * when that root is a session that a removal cut off from its own root, the family that removal recorded
     * ({@link dev.marregui.comando.core.model.SessionSpec#family}). A name that is no session (a client) is its own
     * root.
     */
    public String familyRoot(final String session) {
        String top = session;
        for (final String x : creators(session)) {
            top = x;
        }
        final Optional<SessionState> root = session(top);
        return root.isPresent() && !root.get().spec().family().isEmpty() ? root.get().spec().family() : top;
    }

    /**
     * Whether {@code a} and {@code b} belong to one creation family: one is the other, their chains of creators
     * ({@link #creators}, each with the session itself) meet, or they have one {@link #familyRoot}. A family is a
     * session, its creator chain, and every session it or any of its creators made, so siblings and cousins are in it,
     * also after the user removed their root; the user is in none (record 121, rule 1). A caller that is no session (a
     * client) is its own chain.
     */
    public boolean sameFamily(final String a, final String b) {
        if (a.equals(b)) {
            return true;
        }
        final Set<String> lineage = new LinkedHashSet<>(creators(a));
        lineage.add(a);
        if (lineage.contains(b)) {
            return true;
        }
        for (final String x : creators(b)) {
            if (lineage.contains(x)) {
                return true;
            }
        }
        return familyRoot(a).equals(familyRoot(b));
    }

    /** The open panels bound to the session: its own panel first, then the documents attached to it. */
    public List<PanelState> panelsBoundToSession(final String session) {
        return panels().stream().filter(p -> p.session().equals(session))
                .sorted((a, b) -> Boolean.compare(a.document(), b.document())).toList();
    }

    /**
     * The session's own panel, open: the one panel of comando's own bound to it, titled with its name. A session has
     * one; documents attached to it are not its panel.
     */
    public Optional<PanelState> homePanel(final String session) {
        return session.isEmpty() ? Optional.empty() : find(panels(), p -> !p.document() && p.session().equals(session));
    }

    public int pendingApprovals(final String session) {
        int n = 0;
        for (final Approval a : approvals) {
            if (a.session().equals(session)) {
                n++;
            }
        }
        return n;
    }

    public AppState withPanels(final List<PanelState> newPanels, final PanelId newFocused) {
        final PanelId focused = focused();
        final Map<String, LowerTab> kept = new HashMap<>();
        for (final PanelState p : newPanels) {
            final LowerTab own = panelTabs().get(p.id().value());
            if (own != null) {
                kept.put(p.id().value(), own);
            }
        }
        if (newFocused.equals(focused)) {
            return with(c -> {
                c.panelSet = panelSet.withOpen(newPanels, newFocused);
                c.tabs = tabs.withKept(kept);
            });
        }
        if (newPanels.stream().anyMatch(p -> p.id().equals(focused))) {
            kept.put(focused.value(), lowerTab());
        }
        final LowerTab tab = tabOf(kept.remove(newFocused.value()));
        return with(c -> {
            c.panelSet = panelSet.withOpen(newPanels, newFocused);
            c.tabs = new PanelTabs(tab, kept);
        });
    }

    public AppState withClosed(final List<PanelState> newClosed) {
        return with(c -> c.panelSet = panelSet.withClosed(newClosed));
    }

    /** A closed panel of comando's own, by id. */
    public Optional<PanelState> closedPanel(final PanelId id) {
        return find(closed(), p -> p.id().equals(id));
    }

    /** Whether a panel, open or closed, has this title, ignoring case: a title names one panel to the tools. */
    public boolean titleTaken(final String title) {
        return panels().stream().anyMatch(p -> p.title().equalsIgnoreCase(title)) || closed().stream()
                .anyMatch(p -> p.title().equalsIgnoreCase(title));
    }

    /** The closed panel bound to the session, if any: its own panel, closed (a document is dropped when closed). */
    public Optional<PanelState> closedPanelOfSession(final String session) {
        return session.isEmpty() ? Optional.empty() : find(closed(), p -> p.session().equals(session));
    }

    public AppState withPanel(final PanelState panel) {
        return withPanels(replace(panels(), p -> p.id().equals(panel.id()), panel), focused());
    }

    /** The state with {@code id} focused; this one when it already is. */
    public AppState withFocused(final PanelId id) {
        if (id.equals(focused())) {
            return this;
        }
        return withPanels(panels(), id);
    }

    public AppState withConnections(final List<ConnectionState> newConnections) {
        return with(c -> c.connections = newConnections);
    }

    public AppState withConnection(final ConnectionState connection) {
        return withConnections(replace(connections, c -> c.name().equals(connection.name()), connection));
    }

    public AppState withFolders(final List<FolderRoot> newFolders) {
        return with(c -> c.folders = newFolders);
    }

    public Optional<FolderRoot> folder(final String name) {
        return find(folders, f -> f.name().equals(name));
    }

    public AppState withSessions(final List<SessionState> newSessions) {
        return with(c -> c.sessions = newSessions);
    }

    public AppState withSession(final SessionState session) {
        return withSessions(replace(sessions, s -> s.name().equals(session.name()), session));
    }

    public AppState withSession(final String name, final UnaryOperator<SessionState> change) {
        return session(name).map(s -> withSession(change.apply(s))).orElse(this);
    }

    public AppState withRuns(final List<SqlRun> newRuns) {
        return with(c -> c.runs = newRuns);
    }

    public AppState withRun(final SqlRun run) {
        final List<SqlRun> next = new ArrayList<>(runs.size() + 1);
        for (final SqlRun r : runs) {
            if (!r.panel().equals(run.panel())) {
                next.add(r);
            }
        }
        next.add(run);
        return withRuns(next);
    }

    /** The approvals; once none waits, no panel keeps Approvals as its tab, so a later request selects it afresh. */
    public AppState withApprovals(final List<Approval> newApprovals) {
        Map<String, LowerTab> kept = panelTabs();
        if (newApprovals.isEmpty() && kept.containsValue(LowerTab.APPROVALS)) {
            kept = new HashMap<>(kept);
            kept.values().removeIf(LowerTab.APPROVALS::equals);
        }
        final PanelTabs newTabs = tabs.withKept(kept);
        return with(c -> {
            c.approvals = newApprovals;
            c.tabs = newTabs;
        });
    }

    public AppState withViews(final List<ViewState> newViews) {
        return with(c -> c.views = newViews);
    }

    /**
     * The state with {@code tab} selected for panel {@code id}: now when it is focused, else when it is focused next.
     */
    public AppState withTabFor(final PanelId id, final LowerTab tab) {
        if (id.equals(focused())) {
            return withLowerTab(tab);
        }
        if (panel(id).isEmpty() || tab.equals(panelTabs().get(id.value()))) {
            return this;
        }
        final Map<String, LowerTab> kept = new HashMap<>(panelTabs());
        kept.put(id.value(), tab);
        return with(c -> c.tabs = tabs.withKept(kept));
    }

    /** The state with {@code tab} selected; this one when it already is. */
    public AppState withLowerTab(final LowerTab tab) {
        if (tab.equals(lowerTab())) {
            return this;
        }
        return with(c -> c.tabs = tabs.withSelected(tab));
    }

    /** The standing notice only; the history is unchanged. */
    public AppState withNotice(final Notice newNotice) {
        return with(c -> c.noticeboard = noticeboard.withStanding(newNotice));
    }

    /** The standing notice and the history. */
    public AppState withNotices(final Notice newNotice, final List<Notice> newNotices) {
        return with(c -> c.noticeboard = new Noticeboard(newNotice, newNotices));
    }

    /** Returns this state with the id counter advanced; the id handed out is {@link #nextId()} of the receiver. */
    public AppState withIdTaken() {
        return with(c -> c.nextId = nextId + 1);
    }

    static <T> Optional<T> find(final List<T> list, final Predicate<T> match) {
        for (final T t : list) {
            if (match.test(t)) {
                return Optional.of(t);
            }
        }
        return Optional.empty();
    }

    static <T> List<T> replace(final List<T> list, final Predicate<T> match, final T value) {
        final List<T> next = new ArrayList<>(list.size());
        for (final T t : list) {
            next.add(match.test(t) ? value : t);
        }
        return next;
    }

    /** The tab a panel focused again selects: its own while it still has something to show, else Session. */
    private LowerTab tabOf(final LowerTab kept) {
        if (kept == null
                || kept.kind() == LowerTab.Kind.APPROVALS && approvals.isEmpty()
                || kept.kind() == LowerTab.Kind.VIEW && view(kept.viewId()).isEmpty()) {
            return LowerTab.SESSION;
        }
        return kept;
    }

    /** This state with the components {@code change} sets, and every other one as it is. */
    private AppState with(final Consumer<Copy> change) {
        final Copy copy = new Copy(this);
        change.accept(copy);
        return copy.build();
    }

    /** The components of a state while a copy of it is made. */
    private static final class Copy {
        private PanelSet panelSet;
        private List<ConnectionState> connections;
        private List<SessionState> sessions;
        private List<FolderRoot> folders;
        private List<SqlRun> runs;
        private List<Approval> approvals;
        private List<ViewState> views;
        private PanelTabs tabs;
        private Noticeboard noticeboard;
        private long nextId;

        private Copy(final AppState s) {
            panelSet = s.panelSet;
            connections = s.connections;
            sessions = s.sessions;
            folders = s.folders;
            runs = s.runs;
            approvals = s.approvals;
            views = s.views;
            tabs = s.tabs;
            noticeboard = s.noticeboard;
            nextId = s.nextId;
        }

        private AppState build() {
            return new AppState(panelSet, connections, sessions, folders, runs, approvals, views, tabs, noticeboard,
                    nextId);
        }
    }
}
