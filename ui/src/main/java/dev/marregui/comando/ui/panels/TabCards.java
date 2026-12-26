package dev.marregui.comando.ui.panels;

import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.swing.JComponent;
import javax.swing.JTabbedPane;
import javax.swing.Timer;
import javax.swing.ToolTipManager;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.LinearTickets;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.Topic;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.TopicPort;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.BackgroundTask;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.TopicSource;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.panels.editor.EditorPanel;
import dev.marregui.comando.ui.panels.sessions.CardFacts;
import dev.marregui.comando.ui.panels.sessions.Delegation;
import dev.marregui.comando.ui.panels.sessions.SessionRow;
import dev.marregui.comando.ui.panels.sessions.SessionsSidebar;
import dev.marregui.comando.ui.panels.sessions.TabCard;
import dev.marregui.comando.ui.panels.sessions.TabStatus;

/**
 * The {@link TabCard} of the workspace's tabs and of the sidebar's session rows: when it shows and where, and what it
 * says, the panel's topic and Linear tickets among it. A topic is read when its card first shows, again when the card
 * shows after what it is read from changed, and whenever the card's button asks; never on a timer.
 */
final class TabCards {

    private final JTabbedPane tabs;
    private final PanelTexts texts;
    private final IntentSink intents;
    private final LongSupplier clock;
    /** The open panels by id, the workspace's own map: read, never changed here. */
    private final Map<PanelId, EditorPanel> panels;
    private final Function<PanelId, TabStatus> statusOf;
    /** The state last rendered; null before the first render. */
    private final Supplier<AppState> state;
    /** Each card's topic as last read, by the card's key: its panel's id, or a headless session's key. EDT only. */
    private final Map<String, Topic> topicOf = new HashMap<>();
    /** What each card's topic was last asked from; the same source is asked again only at the user's ask. EDT only. */
    private final Map<String, String> topicAsked = new HashMap<>();
    /**
     * Each session's conversation as last rendered: a new one (a checkpoint's clear, a fresh start) is about something
     * else, so the topics of the session's panels are dropped and read again at the next show. EDT only.
     */
    private final Map<String, String> conversationOf = new HashMap<>();
    /** Cards whose topic is being read. EDT only. */
    private final Set<String> topicReading = new HashSet<>();
    private final TabCard card = new TabCard(key -> readTopic(key, true));
    /** The hover's wait; final fields come before plain ones, so the index it reads is named through {@code this}. */
    private final Timer hover =
            new Timer(ToolTipManager.sharedInstance().getInitialDelay(), _ -> showCard(this.hoverIndex));
    /** Reads the panels' topics; none until the shell gives one. */
    private TopicPort topics = TopicPort.NONE;
    /** A session's transcript by name, which a session panel's topic is read from. */
    private Function<String, Transcript> transcripts = _ -> null;
    /** The tab the pointer rests on, whose card shows when the hover timer fires; -1 when none. */
    private int hoverIndex = -1;
    /** The tab a mouse press landed on: no card for it until the pointer leaves it; -1 when none. */
    private int pressedIndex = -1;
    /** Linear's workspace and team keys as learnt so far, and where they are kept. */
    private LinearTickets.Site site = LinearTickets.Site.NONE;
    private Consumer<LinearTickets.Site> keepSite = _ -> { };
    /** The outline last read, of which session's transcript at which version, with which running background tasks. */
    private String delegationOf = "";
    private long delegationAt = -1;
    private Set<String> delegationRunning = Set.of();
    private List<Delegation.Line> delegation = List.of();

    TabCards(final JTabbedPane tabs, final PanelTexts texts, final IntentSink intents, final LongSupplier clock,
             final Map<PanelId, EditorPanel> panels, final Function<PanelId, TabStatus> statusOf,
             final Supplier<AppState> state) {
        this.tabs = tabs;
        this.texts = texts;
        this.intents = intents;
        this.clock = clock;
        this.panels = panels;
        this.statusOf = statusOf;
        this.state = state;
    }

    /** The hover's wait, and the tabs' listeners: the card stays under its tab and shows where the pointer rests. */
    void listen() {
        hover.setRepeats(false);
        card.onPointerIn(card::stay);
        tabs.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(final ComponentEvent e) {
                placeCard();
            }
        });
        tabs.addMouseMotionListener(new MouseAdapter() {
            @Override
            public void mouseMoved(final MouseEvent e) {
                final int i = tabs.indexAtLocation(e.getX(), e.getY());
                if (i != pressedIndex) {
                    pressedIndex = -1;
                }
                if (i != hoverIndex) {
                    hoverIndex = i;
                    hover.restart();
                }
                if (i < 0 || i == pressedIndex) {
                    hover.stop();
                }
                // off the tab whose card shows, the card closes unless the pointer goes on into it
                if (card.shown() != null && (i < 0 || !(tabs.getComponentAt(i) instanceof EditorPanel v)
                        || !v.panel().id().value().equals(card.shown()))) {
                    card.left();
                } else {
                    card.stay();
                }
            }
        });
    }

    /** The pointer left the tabs: a card not yet shown is not shown; one shown closes unless the pointer goes on in. */
    void exited() {
        hoverIndex = -1;
        pressedIndex = -1;
        hover.stop();
        if (card.shown() != null) {
            card.left();
        }
    }

    /**
     * Any press, a click or the menu's, is the user acting on the tab: its card closes, or never shows, until the
     * pointer leaves the tab and rests on one again.
     */
    void pressed(final MouseEvent e) {
        pressedIndex = tabs.indexAtLocation(e.getX(), e.getY());
        hover.stop();
        if (card.shown() != null && card.over() == tabs) {
            card.stay();
            card.hide();
        }
    }

    void topics(final TopicPort port, final Function<String, Transcript> sessions) {
        topics = port;
        transcripts = sessions;
    }

    void linear(final LinearTickets.Site known, final Consumer<LinearTickets.Site> keep) {
        site = known;
        keepSite = keep;
    }

    /** See {@link Workspace#rowCards()}. */
    SessionsSidebar.Cards rowCards() {
        return new SessionsSidebar.Cards() {
            @Override
            public void show(final String session, final JComponent over, final Rectangle row) {
                showSessionCard(session, over, row, -1);
            }

            @Override
            public void show(final String session, final JComponent over, final Rectangle row, final int beside) {
                showSessionCard(session, over, row, beside);
            }

            @Override
            public void showFacts(final String key,
                                  final String title,
                                  final List<Map.Entry<String, String>> facts,
                                  final String heading,
                                  final String text,
                                  final JComponent over,
                                  final Rectangle row,
                                  final int beside) {
                card.stay();
                card.showOther(Workspace.OTHER_KEY + key, over, row, beside, otherFacts(title, facts), heading, text);
            }

            @Override
            public void updateFacts(final String key,
                                    final String title,
                                    final List<Map.Entry<String, String>> facts,
                                    final String heading,
                                    final String text) {
                if ((Workspace.OTHER_KEY + key).equals(card.shown())) {
                    card.updateOther(otherFacts(title, facts), heading, text);
                }
            }

            @Override
            public boolean showing(final String key) {
                return (Workspace.OTHER_KEY + key).equals(card.shown());
            }

            @Override
            public void stay() {
                card.stay();
            }

            @Override
            public void left() {
                if (card.shown() != null) {
                    card.left();
                }
            }

            @Override
            public LinearTickets.Site linearSite() {
                return site;
            }

            @Override
            public void onClose(final Consumer<Point> r) {
                // a tab's card closing is not a row's
                card.onHidden((over, at) -> {
                    if (over != tabs) {
                        r.accept(at);
                    }
                });
            }
        };
    }

    /** See {@link Workspace#showCard(int)}. */
    void showCard(final int index) {
        if (index >= 0 && index == pressedIndex) {
            return; // pressed since the wait began: the user acts on the tab
        }
        if (index >= 0 && index < tabs.getTabCount() && tabs.getToolTipTextAt(index) != null) {
            hoverIndex = -1; // over the close button: the next move on the tab starts the wait again
            return;
        }
        if (index < 0 || index >= tabs.getTabCount() || !(tabs.getComponentAt(index) instanceof EditorPanel view)) {
            return;
        }
        final PanelId id = view.panel().id();
        final Rectangle r = tabs.getUI().getTabBounds(tabs, index);
        if (r == null) {
            return;
        }
        // shown first, so its read goes ahead of the other tabs'
        card.stay();
        card.show(id.value(), tabs, r, factsOf(id.value()), "", false, false);
        card.tickets(tickets(view.panel(), view));
        readTopic(id.value(), false);
        updateCard(id.value());
    }

    /** {@code session}'s card under {@code row}, or beside the rows from {@code beside} when it is not negative. */
    void showSessionCard(final String session, final JComponent over, final Rectangle row, final int beside) {
        final AppState shown = state.get();
        if (shown == null || shown.session(session).isEmpty()) {
            return;
        }
        card.stay();
        final Optional<EditorPanel> view = sessionPanel(session);
        final String key = view.map(v -> v.panel().id().value()).orElse(Workspace.SESSION_KEY + session);
        card.show(key, over, row, beside, factsOf(key), "", false, false);
        card.tickets(view.map(v -> tickets(v.panel(), v)).orElse(List.of()));
        readTopic(key, false);
        updateCard(key);
    }

    /**
     * The card shown over the tabs, under its tab again: tabs move as others close, are dragged, scroll or the window
     * resizes. A card shown from the sidebar stays under its row.
     */
    void placeCard() {
        final EditorPanel view = card.shown() == null || card.over() != tabs
                ? null : panels.get(new PanelId(card.shown()));
        final int at = view == null ? -1 : tabs.indexOfComponent(view);
        final Rectangle r = at < 0 ? null : tabs.getUI().getTabBounds(tabs, at);
        if (r != null) {
            card.moveUnder(r);
        }
    }

    /** What changes with time alone on the card shown: a session's uptime and its working time move on. */
    void updateShown() {
        if (card.shown() != null) {
            updateCard(card.shown());
        }
    }

    /** The card shown follows its session: status, context, model; it closes when its panel or session is gone. */
    void followShown() {
        if (card.shown() != null) {
            if (exists(card.shown())) {
                updateCard(card.shown());
            } else {
                card.hide();
            }
        }
    }

    void forgetTopicsOfNewConversations(final AppState s) {
        final Set<String> names = new HashSet<>();
        for (final SessionState x : s.sessions()) {
            names.add(x.name());
            final String before = conversationOf.put(x.name(), x.spec().claudeSessionId());
            if (before == null || before.equals(x.spec().claudeSessionId())) {
                continue;
            }
            final List<String> keys = new ArrayList<>();
            keys.add(Workspace.SESSION_KEY + x.name());
            s.panelsBoundToSession(x.name()).forEach(p -> keys.add(p.id().value()));
            for (final String key : keys) {
                topicOf.remove(key);
                topicAsked.remove(key);
                topicReading.remove(key);
                updateCardOf(key);
            }
        }
        conversationOf.keySet().retainAll(names);
        final Predicate<String> removed = key -> key.startsWith(Workspace.SESSION_KEY)
                && !names.contains(key.substring(Workspace.SESSION_KEY.length()));
        topicOf.keySet().removeIf(removed);
        topicAsked.keySet().removeIf(removed);
        topicReading.removeIf(removed);
    }

    /** Drops what the card knows of the removed panel {@code id}, and its card when it shows. */
    void forget(final PanelId id) {
        topicOf.remove(id.value());
        topicAsked.remove(id.value());
        topicReading.remove(id.value());
        if (id.value().equals(card.shown())) {
            card.hide();
        }
    }

    void updateCardOf(final String key) {
        if (key.equals(card.shown())) {
            updateCard(key);
        }
    }

    /** See {@link Workspace#cardShown()}. */
    PanelId cardShown() {
        final String key = card.shown();
        return key == null || key.startsWith(Workspace.SESSION_KEY) ? null : new PanelId(key);
    }

    TabCard card() {
        return card;
    }

    void hide() {
        card.hide();
    }

    boolean hoverWaiting() {
        return hover.isRunning();
    }

    private static CardFacts otherFacts(final String title, final List<Map.Entry<String, String>> facts) {
        return new CardFacts(title, facts.stream().map(f -> new CardFacts.Fact(f.getKey(), f.getValue())).toList());
    }

    /** Where {@code x} works for its topic: the repository it writes to when known, else its working folder. */
    private static String workPlace(final SessionState x) {
        return x.subject().isKnown() ? x.subject().repository() : x.spec().workDir();
    }

    /** The branch {@code x} works on for its topic: its subject's when known, else its working folder's. */
    private static String branchOf(final SessionState x) {
        return x.subject().isKnown() && !x.subject().branch().isEmpty() ? x.subject().branch() : x.branch();
    }

    /** The open panel a session's card is its card of: the focused one when it is the session's, else the first. */
    private Optional<EditorPanel> sessionPanel(final String session) {
        final AppState shown = state.get();
        final List<EditorPanel> open = shown.panelsBoundToSession(session).stream().map(p -> panels.get(p.id()))
                .filter(v -> v != null).toList();
        return open.stream().filter(v -> v.panel().id().equals(shown.focused())).findFirst()
                .or(() -> open.stream().findFirst());
    }

    /**
     * What card {@code key} says above its summary (record 90): its panel's title and facts, with its session's; or a
     * headless session's name and facts.
     */
    private CardFacts factsOf(final String key) {
        final AppState shown = state.get();
        if (shown == null) {
            return new CardFacts("", List.of());
        }
        final long now = clock.getAsLong();
        if (key.startsWith(Workspace.SESSION_KEY)) {
            final String name = key.substring(Workspace.SESSION_KEY.length());
            final Optional<SessionState> session = shown.session(name);
            final CardFacts facts = CardFacts.of(Optional.empty(), session, "", "", now, newestCli(session));
            return facts.title().isEmpty() ? new CardFacts(name, facts.facts()) : facts;
        }
        final PanelId id = new PanelId(key);
        final Optional<PanelState> panel = shown.panel(id);
        final Optional<SessionState> session = panel.map(PanelState::session).filter(x -> !x.isEmpty())
                .flatMap(shown::session);
        final String doing = panel.map(p -> TabStatus.describe(p, shown, statusOf.apply(id), now)).orElse("");
        final String file = texts.file(id).map(f -> Labels.shortPath(f.toString())).orElse("");
        return CardFacts.of(panel, session, doing, file, now, newestCli(session));
    }

    /** The newest CLI version a running session on {@code session}'s engine reported; empty without a session. */
    private String newestCli(final Optional<SessionState> session) {
        return session.map(s -> SessionRow.newestCli(state.get().sessions(), s)).orElse("");
    }

    /**
     * The Linear tickets the panel's text names, the newest command's first; Linear's links in the text, and in the end
     * of the panel's session's conversation, teach which ids are tickets and their addresses.
     */
    private List<LinearTickets.Ticket> tickets(final PanelState p, final EditorPanel view) {
        final String text = view.textEnd(Workspace.PANEL_TEXT_READ);
        LinearTickets.Site learnt = LinearTickets.learn(site, text);
        final Transcript t = p.session().isEmpty() ? null : transcripts.apply(p.session());
        for (int i = t == null ? 0 : t.size() - 1, last = Math.max(0, i - Workspace.LINK_BLOCKS);
             t != null && i >= last; i--) {
            final String said = switch (t.get(i)) {
                case Block.AssistantText a -> a.text();
                case Block.ToolCall c -> {
                    learnt = LinearTickets.learn(learnt, c.inputJson());
                    yield c.resultText();
                }
                case Block.UserPrompt u -> u.text();
                case null, default -> "";
            };
            learnt = LinearTickets.learn(learnt, said);
        }
        if (!learnt.equals(site)) {
            site = learnt;
            keepSite.accept(learnt);
        }
        return LinearTickets.in(text, site, Workspace.MAX_TICKETS);
    }

    /**
     * Asks for the topic of card {@code key} when what it is read from changed since the last ask, or always when
     * {@code force}d (the card's button), ahead of the other cards. A card with nothing to read has no topic.
     */
    private void readTopic(final String key, final boolean force) {
        final String source = topicSource(key);
        if (source == null) {
            return; // its panel or session is gone
        }
        if (source.isEmpty()) {
            topicAsked.remove(key);
            topicOf.remove(key);
            updateCardOf(key);
            return;
        }
        if (!force && source.equals(topicAsked.get(key))) {
            return;
        }
        topicAsked.put(key, source);
        topicReading.add(key);
        updateCardOf(key);
        final String conversation = conversation(key);
        topics.read(key, source, force || key.equals(card.shown()), topic -> Edt.later(() -> {
            if (!exists(key)) {
                return; // closed or removed while it was read
            }
            if (conversation.equals(conversation(key))) {
                topicReading.remove(key);
                topicOf.put(key, topic);
            } else if (source.equals(topicAsked.get(key))) {
                topicReading.remove(key); // the answer is about the conversation before, and nothing was asked since
            }
            updateCardOf(key);
        }));
    }

    /** The conversation card {@code key} is about: its session's now; empty without one. */
    private String conversation(final String key) {
        final AppState shown = state.get();
        return shown == null ? "" : shown.session(sessionOfCard(key)).map(x -> x.spec().claudeSessionId()).orElse("");
    }

    /** Whether card {@code key}'s panel is open, or its headless session still configured. */
    private boolean exists(final String key) {
        if (key.startsWith(Workspace.OTHER_KEY)) {
            // its owner, the Instances tab, keeps it current and closes it
            return true;
        }
        final AppState shown = state.get();
        return key.startsWith(Workspace.SESSION_KEY)
                ? shown != null && shown.session(key.substring(Workspace.SESSION_KEY.length())).isPresent()
                : panels.containsKey(new PanelId(key));
    }

    /**
     * What card {@code key}'s topic is read from: its panel's (see below), or a headless session's end of conversation,
     * headed by where it works; empty when there is nothing; null when the panel or the session is gone.
     */
    private String topicSource(final String key) {
        if (key.startsWith(Workspace.SESSION_KEY)) {
            final String name = key.substring(Workspace.SESSION_KEY.length());
            final AppState shown = state.get();
            final Optional<SessionState> session = shown == null ? Optional.empty() : shown.session(name);
            if (session.isEmpty()) {
                return null;
            }
            final Transcript t = transcripts.apply(name);
            return t == null || t.size() == 0 ? "" : TopicSource.ofSession(name, "", workPlace(session.get()),
                    branchOf(session.get()), t,
                    TopicSource.MAX_CHARS);
        }
        final EditorPanel view = panels.get(new PanelId(key));
        return view == null ? null : topicSource(view.panel(), view);
    }

    /**
     * A session panel's own text, its last paragraph first, with the session's last response and where the session
     * works; when the text is blank, the end of the session's conversation. A panel without a session: the start of its
     * own text with its file. Empty when there is nothing.
     */
    private String topicSource(final PanelState p, final EditorPanel view) {
        if (!p.session().isEmpty()) {
            final AppState shown = state.get();
            final Optional<SessionState> session = shown == null ? Optional.empty() : shown.session(p.session());
            final String workDir = session.map(TabCards::workPlace).orElse("");
            final String branch = session.map(TabCards::branchOf).orElse("");
            final Transcript t = transcripts.apply(p.session());
            final String response = t == null ? "" : TopicSource.lastResponse(t);
            String source = TopicSource.ofPanel(p.title(), p.session(), workDir, branch,
                    view.textEnd(Workspace.PANEL_TEXT_READ), response, TopicSource.MAX_CHARS);
            if (source.isEmpty() && t != null && t.size() > 0) {
                source = TopicSource.ofSession(p.session(), p.title(), workDir, branch, t, TopicSource.MAX_CHARS);
            }
            if (!source.isEmpty()) {
                return source;
            }
        }
        final String file = texts.file(p.id()).map(Path::toString).orElse("");
        return TopicSource.ofText(p.title(), file, view.textStart(TopicSource.MAX_CHARS), TopicSource.MAX_CHARS);
    }

    private void updateCard(final String key) {
        if (key.startsWith(Workspace.OTHER_KEY)) {
            return;
        }
        final boolean reading = topicReading.contains(key);
        final Topic topic = topicOf.get(key);
        final String line;
        final boolean muted;
        if (topic != null && !topic.line().isEmpty()) {
            line = topic.line();
            muted = false;
        } else if (reading) {
            line = "Reading the summary…";
            muted = true;
        } else if (topic != null) {
            line = "No summary: " + topic.problem();
            muted = true;
        } else {
            line = "Nothing to summarise yet";
            muted = true;
        }
        card.update(factsOf(key), line, muted, reading);
        final String session = sessionOfCard(key);
        card.agents(session.isEmpty() ? List.of() : delegation(session),
                id -> intents.dispatch(new Intent.OpenSubagent(session, id)));
    }

    /** The session a card is of: a headless session's, or its panel's; empty for a panel without one. */
    private String sessionOfCard(final String key) {
        final AppState shown = state.get();
        if (shown == null) {
            return "";
        }
        if (key.startsWith(Workspace.SESSION_KEY)) {
            return key.substring(Workspace.SESSION_KEY.length());
        }
        return shown.panel(new PanelId(key)).map(PanelState::session).orElse("");
    }

    /** {@code session}'s sub-agents for its card (record 109), read from its transcript when it changed. */
    private List<Delegation.Line> delegation(final String session) {
        final Transcript t = transcripts.apply(session);
        if (t == null) {
            return List.of();
        }
        final Set<String> running = state.get().session(session).map(x -> x.tasks().stream()
                .filter(task -> task.kind().equals("local_agent")).map(BackgroundTask::id)
                .collect(Collectors.toSet())).orElse(Set.of());
        if (!session.equals(delegationOf) || t.version() != delegationAt || !running.equals(delegationRunning)) {
            delegationOf = session;
            delegationAt = t.version();
            delegationRunning = running;
            delegation = Delegation.of(t, running);
        }
        return delegation;
    }
}
