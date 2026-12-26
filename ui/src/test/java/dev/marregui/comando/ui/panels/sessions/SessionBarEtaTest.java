package dev.marregui.comando.ui.panels.sessions;

import java.awt.Component;
import java.awt.Container;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import javax.swing.JLabel;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.BackgroundTask;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionEta;
import dev.marregui.comando.core.state.SessionEta.Run;
import dev.marregui.comando.core.state.SessionEta.Run.Source;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.kit.theme.Theme;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/// [SessionBar]'s ETA, always on: the run's line and its card.
/// - running: UTC start and estimated delivery, followed by elapsed time
/// - late: attention colour; an ended run freezes its elapsed time and is muted
/// - no run yet says so; the checkpoint turns the line purple and ends it with how to carry on
/// - the card says the run, its deadline's source, its times and what the session does now
class SessionBarEtaTest {

    /// 2026-11-15 11:00:00 UTC.
    private static final long NOW_MILLIS = 1_794_740_400_000L;
    private static final long MINUTE_MILLIS = 60_000L;
    /// 10:48:00 UTC, twelve minutes before now.
    private static final long STARTED_MILLIS = NOW_MILLIS - 12 * MINUTE_MILLIS;

    /// A timeboxed run shows its start, timebox end and elapsed time, even if the session reports a percentage.
    @Test
    void aRunningTimeboxShowsItsStartDeadlineAndElapsedTime() {
        final SessionEta e = eta(new Run(STARTED_MILLIS, NOW_MILLIS + 30 * MINUTE_MILLIS, Source.BOX, 60,
                NOW_MILLIS - 4 * MINUTE_MILLIS, 0L));
        assertThat(SessionBar.hudText(e, NOW_MILLIS))
                .isEqualTo("Started 10:48 UTC ▸ Due 11:30 UTC ▸ Elapsed 12 min 00 s");
        assertThat(SessionBar.lineColour(open(e), NOW_MILLIS)).isEqualTo(Theme.MUTED);
    }

    /// comando's default deadline is marked `~`; a session's estimate is not.
    @Test
    void aDefaultDeadlineIsMarkedApproximate() {
        final Run run = new Run(STARTED_MILLIS, NOW_MILLIS + 5 * MINUTE_MILLIS, Source.DEFAULT, -1, 0L, 0L);
        assertThat(SessionBar.hudText(eta(run), NOW_MILLIS))
                .isEqualTo("Started 10:48 UTC ▸ ETA ~11:05 UTC ▸ Elapsed 12 min 00 s");
        assertThat(SessionBar.hudText(eta(new Run(STARTED_MILLIS, NOW_MILLIS + 5 * MINUTE_MILLIS, Source.ESTIMATE, -1,
                0L, 0L)), NOW_MILLIS)).isEqualTo("Started 10:48 UTC ▸ ETA 11:05 UTC ▸ Elapsed 12 min 00 s");
    }

    /// A run turns gold past its deadline, while the line keeps the forecast and elapsed time.
    @Test
    void anOverdueForecastStaysVisibleInAttentionColour() {
        final long deadlineMillis = NOW_MILLIS - 5 * MINUTE_MILLIS - 1L;
        final SessionEta e = eta(new Run(STARTED_MILLIS, deadlineMillis, Source.ESTIMATE, -1, 0L, 0L));
        assertThat(SessionBar.hudText(e, NOW_MILLIS))
                .isEqualTo("Started 10:48 UTC ▸ ETA 10:54 UTC ▸ Elapsed 12 min 00 s");
        assertThat(SessionBar.lineColour(open(e), NOW_MILLIS)).isEqualTo(Theme.ATTENTION);
        assertThat(SessionBar.lineColour(open(e), deadlineMillis)).isEqualTo(Theme.MUTED);
    }

    /// A revised delivery estimate is visible even with a timebox. Elapsed switches from seconds to minutes.
    @Test
    void aRevisedEstimateKeepsTheStartAndUpdatesDelivery() {
        final Run run = new Run(NOW_MILLIS, NOW_MILLIS + 30 * MINUTE_MILLIS, Source.BOX, 60, NOW_MILLIS, 0L);
        final SessionEta first = new SessionEta("", 0L, "shipped", NOW_MILLIS + 5 * MINUTE_MILLIS,
                30, NOW_MILLIS, NOW_MILLIS).withRun(run);
        final SessionEta revised = new SessionEta("", 0L, "shipped", NOW_MILLIS + 10 * MINUTE_MILLIS,
                30, NOW_MILLIS, NOW_MILLIS + MINUTE_MILLIS).withRun(run);
        assertThat(SessionBar.hudText(first, NOW_MILLIS + 59_999L))
                .isEqualTo("Started 11:00 UTC ▸ ETA 11:05 UTC ▸ Elapsed 59 s");
        assertThat(SessionBar.hudText(revised, NOW_MILLIS + MINUTE_MILLIS))
                .isEqualTo("Started 11:00 UTC ▸ ETA 11:10 UTC ▸ Elapsed 1 min 00 s");
        assertThat(SessionBar.lineColour(open(first), NOW_MILLIS + 6 * MINUTE_MILLIS))
                .isEqualTo(Theme.ATTENTION);
        final SessionEta later = new SessionEta("", 0L, "shipped", NOW_MILLIS + 40 * MINUTE_MILLIS,
                30, NOW_MILLIS, NOW_MILLIS + MINUTE_MILLIS).withRun(run);
        assertThat(SessionBar.lineColour(open(later), NOW_MILLIS + 31 * MINUTE_MILLIS)).isEqualTo(Theme.MUTED);
    }

    /// The line and card identify the UTC day when the start and ETA are on different dates.
    @Test
    void startAndDeliveryKeepTheirUtcDateAcrossMidnight() {
        final long startMillis = Instant.parse("2026-11-15T23:59:30Z").toEpochMilli();
        final long deliveryMillis = startMillis + MINUTE_MILLIS;
        final long nowMillis = startMillis + 45_000L;
        final SessionEta e = eta(new Run(startMillis, deliveryMillis, Source.ESTIMATE, -1, 0L, 0L));
        assertThat(SessionBar.hudText(e, nowMillis))
                .isEqualTo("Started Nov 15 23:59 UTC ▸ ETA 00:00 UTC ▸ Elapsed 45 s");
        assertThat(SessionBar.etaCard(open(e), nowMillis).head().facts())
                .extracting(CardFacts.Fact::label, CardFacts.Fact::value)
                .containsSubsequence(tuple("Started", "Nov 15 23:59:30 UTC"), tuple("ETA", "00:00:30 UTC, 1 min left"),
                        tuple("Elapsed", "45 s"));
    }

    /// An ended run says how long it took and how it met its deadline, in whole minutes; within a minute it is on
    /// time; a run ended past its deadline stays muted.
    @Test
    void anEndedRunSaysHowItMetItsDeadline() {
        final long startedMillis = NOW_MILLIS - 60 * MINUTE_MILLIS;
        final long deadlineMillis = startedMillis + 28 * MINUTE_MILLIS;
        final SessionEta early = eta(new Run(startedMillis, deadlineMillis, Source.BOX, 90, startedMillis,
                startedMillis + 27 * MINUTE_MILLIS));
        assertThat(SessionBar.hudText(early, NOW_MILLIS))
                .isEqualTo("Started 10:00 UTC ▸ Due 10:28 UTC ▸ Took 27 min 00 s");
        assertThat(SessionBar.etaCard(open(early), NOW_MILLIS).head().facts())
                .extracting(CardFacts.Fact::label, CardFacts.Fact::value)
                .contains(tuple("Due", "10:28:00 UTC, done, 1 min early"));
        final SessionEta late = eta(new Run(startedMillis, deadlineMillis, Source.DEFAULT, -1, 0L,
                deadlineMillis + 3 * MINUTE_MILLIS + 30_000L));
        assertThat(SessionBar.hudText(late, NOW_MILLIS))
                .isEqualTo("Started 10:00 UTC ▸ ETA ~10:28 UTC ▸ Took 31 min 30 s");
        assertThat(SessionBar.lineColour(open(late), NOW_MILLIS)).isEqualTo(Theme.MUTED);
        for (final long offsetMillis : new long[]{1 - MINUTE_MILLIS, MINUTE_MILLIS - 1L}) {
            final Run run = new Run(startedMillis, deadlineMillis, Source.ESTIMATE, -1, 0L,
                    deadlineMillis + offsetMillis);
            assertThat(SessionBar.etaCard(open(eta(run)), NOW_MILLIS).head().facts())
                    .extracting(CardFacts.Fact::label, CardFacts.Fact::value)
                    .contains(tuple("ETA", "10:28:00 UTC, done, on time"));
        }
    }

    /// Before its first run a session's line says so, muted.
    @Test
    void noRunYetSaysSo() {
        assertThat(SessionBar.hudText(SessionEta.NONE, NOW_MILLIS)).isEqualTo("no run yet");
        assertThat(SessionBar.lineColour(open(SessionEta.NONE), NOW_MILLIS)).isEqualTo(Theme.MUTED);
    }

    /// While the checkpoint runs the line is purple, even late, and ends with how to carry on; once it ends the hint
    /// goes.
    @Test
    void theCheckpointTurnsTheLinePurpleAndSaysHowToCarryOn() {
        final SessionEta late = eta(new Run(STARTED_MILLIS, NOW_MILLIS - MINUTE_MILLIS, Source.ESTIMATE, -1, 0L, 0L));
        final SessionState locked = busy(late).withCheckpointTurns(1);
        assertThat(SessionBar.lineText(locked, NOW_MILLIS))
                .isEqualTo("Started 10:48 UTC ▸ ETA 10:59 UTC ▸ Elapsed 12 min 00 s ▸ checkpoint · "
                        + "Stop to carry on");
        assertThat(SessionBar.lineColour(locked, NOW_MILLIS)).isEqualTo(Theme.THINKING);
        assertThat(SessionBar.lineText(busy(late), NOW_MILLIS)).doesNotContain(SessionBar.LOCKED_HINT);
        assertThat(SessionBar.lineColour(busy(late), NOW_MILLIS)).isEqualTo(Theme.ATTENTION);
    }

    /// The card shows the start, delivery and elapsed time in order, and lists the timebox separately.
    @Test
    void aRunningTasksCardSaysEveryFactInOrder() {
        final SessionEta e = new SessionEta("build", NOW_MILLIS + 8 * MINUTE_MILLIS, "shipped",
                NOW_MILLIS + 20 * MINUTE_MILLIS, 30, STARTED_MILLIS, NOW_MILLIS - MINUTE_MILLIS)
                .withRun(new Run(STARTED_MILLIS, STARTED_MILLIS + 30 * MINUTE_MILLIS, Source.BOX, 60,
                        NOW_MILLIS - 4 * MINUTE_MILLIS - 2_000L, 0L));
        final SessionState ss = SessionState.closed(SessionSpec.fresh("work", "/w")).withStatus(Status.OPEN, "")
                .withTurns(3, NOW_MILLIS - 90_000L).withActivity("Bash", NOW_MILLIS).withEta(e);
        final SessionBar.CardText card = SessionBar.etaCard(ss, NOW_MILLIS);
        assertThat(card.head().title()).isEqualTo("ETA · work");
        assertThat(card.head().facts()).extracting(CardFacts.Fact::label, CardFacts.Fact::value).containsExactly(
                tuple("Run", "task"),
                tuple("Started", "10:48:00 UTC"),
                tuple("ETA", "11:20:00 UTC, 20 min left"),
                tuple("Elapsed", "12 min 00 s"),
                tuple("Timing from", "session estimate, 32 min"),
                tuple("Step", "build · due 11:08:00 UTC, 8 min left"),
                tuple("Goal", "shipped"),
                tuple("Timebox", "30 min, given at 10:48:00 UTC · ends 11:18:00 UTC, 18 min left"),
                tuple("Doing", "Bash"),
                tuple("Turn started", "10:58:30 UTC, 1 min 30 s ago"),
                tuple("Queued", "2 prompts"),
                tuple("Now", "11:00:00 UTC"));
        assertThat(card.text()).startsWith("The run is the task the session declared");
    }

    /// The card reports the source and span of the displayed delivery time, including a cleared run's timebox.
    @Test
    void theCardNamesTheSourceOfTheDisplayedDeliveryTime() {
        final SessionEta cleared = SessionEta.NONE.withRun(new Run(STARTED_MILLIS, STARTED_MILLIS + 30 * MINUTE_MILLIS,
                Source.BOX, -1, 0L, NOW_MILLIS));
        final SessionEta goal = SessionEta.NONE.withRun(new Run(STARTED_MILLIS, STARTED_MILLIS + 20 * MINUTE_MILLIS,
                Source.ESTIMATE, -1, 0L, 0L));
        assertThat(SessionBar.etaCard(open(cleared), NOW_MILLIS).head().facts()).extracting(CardFacts.Fact::label,
                CardFacts.Fact::value).contains(tuple("Timing from", "timebox 30 min"));
        assertThat(SessionBar.etaCard(open(goal), NOW_MILLIS).head().facts()).extracting(CardFacts.Fact::label,
                CardFacts.Fact::value).contains(tuple("Timing from", "session estimate, 20 min"));
    }

    /// The card keeps reported steps and the recorded deadline when a timeboxed run ends.
    @Test
    void aFinishedTasksCardKeepsItsTimeboxWithoutACountdown() {
        final long deadlineMillis = STARTED_MILLIS + 30 * MINUTE_MILLIS;
        final SessionEta e = new SessionEta("build", NOW_MILLIS + MINUTE_MILLIS, "shipped",
                NOW_MILLIS + 5 * MINUTE_MILLIS, 30, STARTED_MILLIS, NOW_MILLIS)
                .withRun(new Run(STARTED_MILLIS, deadlineMillis, Source.BOX, 100, NOW_MILLIS, NOW_MILLIS));
        final List<CardFacts.Fact> facts = SessionBar.etaCard(open(e), NOW_MILLIS).head().facts();
        assertThat(facts).extracting(CardFacts.Fact::label, CardFacts.Fact::value)
                .contains(tuple("Due", "11:18:00 UTC, done, 18 min early"), tuple("Goal", "shipped"),
                        tuple("Step", "build · due 11:01:00 UTC, 1 min left"),
                        tuple("Timebox", "30 min, given at 10:48:00 UTC · ends 11:18:00 UTC"));
        final String finishedLine = "Started 10:48 UTC ▸ Due 11:18 UTC ▸ Took 12 min 00 s";
        assertThat(SessionBar.hudText(e, NOW_MILLIS)).isEqualTo(finishedLine);
        final long laterMillis = NOW_MILLIS + MINUTE_MILLIS;
        for (final long setAtMillis : new long[]{NOW_MILLIS, laterMillis}) {
            final SessionEta followUp = new SessionEta("summary", laterMillis + MINUTE_MILLIS, "", 0L,
                    0, 0L, setAtMillis).withRun(e.run());
            assertThat(SessionBar.hudText(followUp, laterMillis)).isEqualTo(finishedLine);
            assertThat(SessionBar.etaCard(open(followUp), laterMillis).head().facts())
                    .extracting(CardFacts.Fact::label, CardFacts.Fact::value)
                    .contains(tuple("Due", "11:18:00 UTC, done, 18 min early"),
                            tuple("Step", "summary · due 11:02:00 UTC, 1 min left"));
        }
    }

    /// A new default turn's card shows its own step and skips the previous task's details.
    @Test
    void aNewTurnsCardShowsOnlyItsOwnStep() {
        final Run turn = new Run(NOW_MILLIS, NOW_MILLIS + 5 * MINUTE_MILLIS, Source.DEFAULT, -1, 0L, 0L);
        final SessionEta previousTask = new SessionEta("build", NOW_MILLIS + MINUTE_MILLIS, "shipped",
                NOW_MILLIS + 2 * MINUTE_MILLIS, 30, STARTED_MILLIS, NOW_MILLIS).withRun(turn);
        final SessionEta previousStep = new SessionEta("build", NOW_MILLIS + MINUTE_MILLIS, "", 0L, 0, 0L,
                STARTED_MILLIS).withRun(turn);
        final SessionEta current = new SessionEta("lint", NOW_MILLIS + MINUTE_MILLIS, "", 0L, 0, 0L,
                NOW_MILLIS).withRun(turn);
        assertThat(SessionBar.etaCard(open(previousTask), NOW_MILLIS).head().facts()).extracting(CardFacts.Fact::label)
                .doesNotContain("Step", "Goal", "Timebox");
        assertThat(SessionBar.etaCard(open(previousStep), NOW_MILLIS).head().facts()).extracting(CardFacts.Fact::label)
                .doesNotContain("Step");
        assertThat(SessionBar.etaCard(open(current), NOW_MILLIS).head().facts())
                .extracting(CardFacts.Fact::label, CardFacts.Fact::value)
                .contains(tuple("Step", "lint · due 11:01:00 UTC, 1 min left"));
    }

    /// An ended turn's card says how long it took, how it met its default deadline and the median it came from.
    /// A session waiting on background work says on what and since when.
    @Test
    void anEndedTurnsCardSaysHowItEndedAndWhatTheSessionWaitsOn() {
        final long startedMillis = NOW_MILLIS - 40 * MINUTE_MILLIS;
        final SessionEta e = SessionEta.NONE.withTurn(2 * MINUTE_MILLIS).withTurn(4 * MINUTE_MILLIS)
                .withTurn(6 * MINUTE_MILLIS)
                .withRun(new Run(startedMillis, startedMillis + 4 * MINUTE_MILLIS, Source.DEFAULT, -1, 0L,
                        startedMillis + 7 * MINUTE_MILLIS));
        final SessionState ss = SessionState.closed(SessionSpec.fresh("work", "/w")).withStatus(Status.OPEN, "")
                .withTasks(List.of(new BackgroundTask("a1", "local_agent", "review agent", 0L)), NOW_MILLIS - 5_000L)
                .withEta(e);
        assertThat(SessionBar.etaCard(ss, NOW_MILLIS).head().facts())
                .extracting(CardFacts.Fact::label, CardFacts.Fact::value)
                .containsExactly(
                        tuple("Run", "turn"),
                        tuple("Started", "10:20:00 UTC"),
                        tuple("ETA", "10:24:00 UTC, done, 3 min late"),
                        tuple("Took", "7 min 00 s"),
                        tuple("Timing from", "default 4 min: the median of the session's last turns, 5 min before any"),
                        tuple("Waiting on", "review agent"),
                        tuple("Since", "10:59:55 UTC, 5 s ago"),
                        tuple("Now", "11:00:00 UTC"));
    }

    /// A turn with no turn behind it names the five-minute default; before any run the card says none yet; while the
    /// checkpoint runs it says how to carry on.
    @Test
    void theCardNamesTheFirstDefaultNoRunAndTheCheckpoint() {
        final SessionEta first = eta(new Run(STARTED_MILLIS, STARTED_MILLIS + 5 * MINUTE_MILLIS, Source.DEFAULT, -1,
                0L, 0L));
        assertThat(SessionBar.etaCard(open(first), NOW_MILLIS).head().facts()).extracting(CardFacts.Fact::label,
                CardFacts.Fact::value).contains(
                tuple("Timing from", "default 5 min: the median of the session's last turns, 5 min before any"),
                tuple("ETA", "10:53:00 UTC, 7 min late"));
        assertThat(SessionBar.etaCard(open(SessionEta.NONE), NOW_MILLIS).head().facts())
                .extracting(CardFacts.Fact::label, CardFacts.Fact::value)
                .containsExactly(tuple("Run", "none yet"), tuple("Now", "11:00:00 UTC"));
        assertThat(SessionBar.etaCard(busy(first).withCheckpointTurns(1), NOW_MILLIS).head().facts())
                .extracting(CardFacts.Fact::label, CardFacts.Fact::value)
                .contains(tuple("Doing", "checkpoint · working"), tuple("To carry on", SessionBar.LOCKED_HINT));
    }

    /// A stopped session with no run shows "no run yet", muted; the label stays shown as the session starts.
    @Test
    void theBarShowsTheLineForEverySession() throws Exception {
        final PanelId id = PanelId.random();
        final SessionState stopped = SessionState.closed(SessionSpec.fresh("work", "/w"));
        final boolean[] shown = new boolean[2];
        final String[] text = new String[1];
        final JLabel[] eta = new JLabel[1];
        SwingUtilities.invokeAndWait(() -> {
            final SessionBar bar = new SessionBar(_ -> { });
            final AppState s = AppState.initial(List.of(new PanelState(id, "work", "", "work")), List.of(),
                    List.of(stopped));
            bar.render(s);
            eta[0] = label(bar);
            shown[0] = eta[0].isVisible();
            text[0] = eta[0].getText();
            bar.render(s.withSession("work", x -> x.withStatus(Status.OPEN, "")));
            shown[1] = eta[0].isVisible();
        });
        assertThat(shown).containsExactly(true, true);
        assertThat(text[0]).isEqualTo("no run yet");
        assertThat(eta[0].getForeground()).isEqualTo(Theme.MUTED);
    }

    /// The shell's one-second tick draws a running run's line again, so its elapsed time moves.
    @Test
    void theTickMovesARunningLine() throws Exception {
        final PanelId id = PanelId.random();
        final long startedMillis = System.currentTimeMillis() - 65_000L;
        final SessionState running = SessionState.closed(SessionSpec.fresh("work", "/w")).withStatus(Status.OPEN, "")
                .withEta(eta(new Run(startedMillis, startedMillis + 10 * MINUTE_MILLIS, Source.DEFAULT, -1, 0L, 0L)));
        final String[] text = new String[1];
        SwingUtilities.invokeAndWait(() -> {
            final SessionBar bar = new SessionBar(_ -> { });
            bar.render(AppState.initial(List.of(new PanelState(id, "work", "", "work")), List.of(), List.of(running)));
            final JLabel eta = label(bar);
            eta.setText("stale");
            bar.tick();
            text[0] = eta.getText();
        });
        assertThat(text[0]).matches("Started .+ UTC ▸ ETA ~.+ UTC ▸ Elapsed 1 min 0\\d s");
    }

    /// The label asks for at most [SessionBar#ETA_COLUMNS] digit widths: a checkpoint's line after a late run ends in
    /// an ellipsis rather than take the session name's width.
    @Test
    void theLineKeepsItsWidthCap() throws Exception {
        final PanelId id = PanelId.random();
        final long startedMillis = System.currentTimeMillis() - 72 * MINUTE_MILLIS;
        final SessionState locked = busy(eta(new Run(startedMillis, startedMillis + 30 * MINUTE_MILLIS,
                Source.DEFAULT, 60, startedMillis + 50 * MINUTE_MILLIS, 0L))).withCheckpointTurns(1);
        final int[] widths = new int[2];
        SwingUtilities.invokeAndWait(() -> {
            final SessionBar bar = new SessionBar(_ -> { });
            bar.render(AppState.initial(List.of(new PanelState(id, "work", "", "work")), List.of(), List.of(locked)));
            final JLabel eta = label(bar);
            eta.setText(eta.getText() + " and a long tail of words that the bar has no room for at all");
            widths[0] = eta.getPreferredSize().width;
            widths[1] = eta.getFontMetrics(eta.getFont()).charWidth('0') * SessionBar.ETA_COLUMNS + eta.getInsets().left
                    + eta.getInsets().right;
        });
        assertThat(widths[0]).isEqualTo(widths[1]);
    }

    private static SessionEta eta(final Run run) {
        return SessionEta.NONE.withRun(run);
    }

    private static SessionState open(final SessionEta e) {
        return SessionState.closed(SessionSpec.fresh("work", "/w")).withStatus(Status.OPEN, "").withEta(e);
    }

    private static SessionState busy(final SessionEta e) {
        return SessionState.closed(SessionSpec.fresh("work", "/w"))
                .withStatus(Status.OPEN, "").withTurns(1, 1L).withEta(e);
    }

    private static JLabel label(final SessionBar bar) {
        return find(bar.component()).orElseThrow();
    }

    private static Optional<JLabel> find(final Component c) {
        if (c instanceof JLabel l && "ETA".equals(l.getAccessibleContext().getAccessibleName())) {
            return Optional.of(l);
        }
        if (c instanceof Container k) {
            for (final Component child : k.getComponents()) {
                final Optional<JLabel> hit = find(child);
                if (hit.isPresent()) {
                    return hit;
                }
            }
        }
        return Optional.empty();
    }
}
