package dev.marregui.comando.core.reduce;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.EditMode;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.PlanUsage;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.StartMode;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.resource.SessionKind;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.BackgroundTask;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.Reflection;
import dev.marregui.comando.core.state.RunStatus;
import dev.marregui.comando.core.state.SessionInfo;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.Specs;
import dev.marregui.comando.testkit.States;

import static dev.marregui.comando.testkit.States.P1;
import static dev.marregui.comando.testkit.States.P2;
import static org.assertj.core.api.Assertions.assertThat;

/// [Reducer] turns each intent into the next state and the effects to run: SQL runs, prompts and sessions, folders,
/// notices.
/// - SQL on a closed connection opens it first; a rerun cancels the previous run and drops its late events.
/// - Runs of two panels are independent; cancel, progress, completion and failure set the run's status and notice.
/// - Folders are read and watched by name in their order, added unless one has the name, and replaced by `folders.json`
///   without writing it.
/// - Entries go to the Trash only from a deletable folder, never the folder itself or a path outside it.
/// - A prompt on a closed session starts the session, then sends; another session's prompt starts it only for its
///   creator.
class ReducerTest {

    private static final PanelId P3 = new PanelId("p3");
    private final FakeClock clock = new FakeClock();
    private Reducer reducer = new Reducer(clock);
    private AppState state = States.twoPanels();
    private List<Effect> effects = List.of();

    // ---- SQL runs

    /// SQL on a closed connection emits OpenDb then ExecuteSql with request id 1, queues the run, marks the connection
    /// opening, brings the results tab forward, and advances the next id to 2.
    @Test
    void sqlOnClosedConnectionOpensItThenExecutesWithAFreshId() {
        apply(new Intent.RunText(P1, "SELECT 1", Target.AUTO));

        assertThat(effects).containsExactly(new Effect.OpenDb(States.LOCAL), new Effect.ExecuteSql(1L, States.LOCAL,
                "SELECT 1"));
        assertThat(run(P1).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(state.connection("local").orElseThrow().status()).isEqualTo(Status.OPENING);
        assertThat(state.lowerTab()).isEqualTo(LowerTab.RESULTS);
        assertThat(state.nextId()).isEqualTo(2L);
    }

    /// Running again in a panel cancels and releases the previous run, takes a new id, ignores the superseded run's
    /// late events, and keeps the rerun's own notice instead of the late failure.
    @Test
    void rerunCancelsAndReleasesThePreviousRunAndDropsItsLateEvents() {
        apply(new Intent.RunText(P1, "SELECT 1", Target.AUTO));
        apply(new Intent.SqlStarted(1L));
        apply(new Intent.RunText(P1, "SELECT 2", Target.AUTO));

        assertThat(effects).containsExactly(new Effect.CancelSql(1L), new Effect.ReleaseResult(1L),
                new Effect.ExecuteSql(2L, States.LOCAL, "SELECT 2"));
        assertThat(run(P1).requestId()).isEqualTo(2L);

        // the first run's events arrive after it was superseded: dropped
        apply(new Intent.SqlCompleted(1L, 10, -1L, false, 1, 1, 2));
        apply(new Intent.SqlFailed(1L, "canceling statement due to user request", 3));
        assertThat(run(P1).requestId()).isEqualTo(2L);
        assertThat(run(P1).status()).isEqualTo(RunStatus.QUEUED);
        // the late failure of the superseded run reaches no notice; the re-run's own notice stands
        assertThat(state.notice().text()).startsWith("Stopped the statement");
    }

    /// Cancelling the one run that waits for its connection to open closes the connection, so the next run logs in anew
    /// and does not wait for that login; while another panel's run waits for it too, or once it is open, it stays.
    @Test
    void cancellingTheOnlyRunThatWaitsForAConnectionClosesIt() {
        apply(new Intent.RunText(P1, "SELECT 1", Target.AUTO));
        apply(new Intent.RunText(P2, "SELECT 2", Target.AUTO));
        apply(new Intent.CancelRun(P1));
        assertThat(effects).as("P2's run waits for it").containsExactly(new Effect.CancelSql(1L));
        assertThat(state.connection("local").orElseThrow().status()).isEqualTo(Status.OPENING);

        apply(new Intent.CancelRun(P2));
        assertThat(effects).containsExactly(new Effect.CancelSql(2L), new Effect.CloseDb("local"));
        assertThat(run(P2).status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(state.connection("local").orElseThrow().status()).isEqualTo(Status.CLOSING);

        apply(new Intent.ConnectionClosed("local"));
        apply(new Intent.RunText(P1, "SELECT 3", Target.AUTO));
        assertThat(effects).as("logs in anew").contains(new Effect.OpenDb(States.LOCAL));
        apply(new Intent.ConnectionOpened("local"));
        apply(new Intent.CancelRun(P1));
        assertThat(effects).as("an open one stays").hasSize(1);
        assertThat(state.connection("local").orElseThrow().status()).isEqualTo(Status.OPEN);
    }

    /// A cdb inside comando has no login to end: cancelling the run that waits for it leaves it opening.
    @Test
    void cancellingARunLeavesACdbInsideComandoOpening() {
        state = state.withConnections(List.of(ConnectionState.closed(new ConnectionSpec("local", "cdb:/data", 8812,
                "qdb", "admin", "", false))));
        apply(new Intent.RunText(P1, "SELECT 1", Target.AUTO));
        apply(new Intent.CancelRun(P1));
        assertThat(effects).containsExactly(new Effect.CancelSql(1L));
        assertThat(state.connection("local").orElseThrow().status()).isEqualTo(Status.OPENING);
    }

    /// Reading and watching folders by name emits them in configured order, dropping unknown names, each watched one
    /// with its open subfolders; none open watches none; a loaded tree is shown unless it was read with since-edited
    /// settings or its folder was removed; the state is unchanged.
    @Test
    void foldersAreReadAndWatchedByNameInTheirOrderAndShownWithoutTouchingTheState() {
        final FolderRoot kb = new FolderRoot("KB", "/kb", "ALPHA.md", List.of());
        final FolderRoot notes = new FolderRoot("Notes", "/n", "", List.of());
        state = state.withFolders(List.of(kb, notes));
        final AppState before = state;
        apply(new Intent.BrowseFolders(List.of("Notes", "gone", "KB")));
        assertThat(effects).as("configured order; an unknown name is dropped")
                .containsExactly(new Effect.ReadFolders(List.of(kb, notes)));
        apply(new Intent.WatchFolders(List.of("Notes")));
        assertThat(effects).containsExactly(new Effect.WatchFolders(List.of(notes)));
        apply(new Intent.WatchFolders(List.of("Notes"), Map.of("Notes", List.of("/n/tools"))));
        assertThat(effects).as("the open subfolders go with the folders").containsExactly(
                new Effect.WatchFolders(List.of(notes), Map.of("Notes", List.of("/n/tools"))));
        apply(new Intent.WatchFolders(List.of()));
        assertThat(effects).as("none open: none watched").containsExactly(new Effect.WatchFolders(List.of()));
        final ViewSpec.TreeNode tree = new ViewSpec.TreeNode("KB", "/kb", List.of());
        apply(new Intent.FolderLoaded(kb, tree));
        assertThat(effects).containsExactly(new Effect.ShowFolder(kb, tree));
        apply(new Intent.FolderLoaded(new FolderRoot("KB", "/old", "ALPHA.md", List.of()), tree));
        assertThat(effects).as("read with settings since edited: dropped").isEmpty();
        apply(new Intent.FolderLoaded(new FolderRoot("Gone", "/g", "", List.of()), tree));
        assertThat(effects).as("a folder since removed: dropped").isEmpty();
        final PlanUsage usage = new PlanUsage(List.of(new PlanUsage.Window("Session", 5, "Oct 14 at 7:19pm")), 1L, "");
        apply(new Intent.PlanUsageRead(usage));
        assertThat(effects).containsExactly(new Effect.ShowPlanUsage(usage));
        assertThat(state).isSameAs(before);
    }

    /// A group of folders under one parent reads as a folder of its own, its group's name in capitals (record 118):
    /// watched and browsed by that name, its tree shown; it is no configured folder, so the state is unchanged.
    @Test
    void aGroupsRowIsReadAsAFolderOfItsOwn() {
        final FolderRoot memory = new FolderRoot("Memory", "/b/MEMORY", "", List.of(), "memory", false, "", "Brain");
        final FolderRoot kb = new FolderRoot("KB", "/b/KB", "", List.of(), "knowledge", false, "", "Brain");
        state = state.withFolders(List.of(memory, kb));
        final FolderRoot brain = new FolderRoot("BRAIN", "/b", "", List.of("MEMORY", "KB"), "folder", false, "",
                "Brain");
        final AppState before = state;
        apply(new Intent.WatchFolders(List.of("BRAIN", "Memory")));
        assertThat(effects).containsExactly(new Effect.WatchFolders(List.of(memory, brain)));
        final ViewSpec.TreeNode tree = new ViewSpec.TreeNode("BRAIN", "/b", List.of());
        apply(new Intent.FolderLoaded(brain, tree));
        assertThat(effects).containsExactly(new Effect.ShowFolder(brain, tree));
        assertThat(state).isSameAs(before);
    }

    /// A new folder goes after the others and is saved and watched; one whose name is taken is refused with an error
    /// notice and nothing saved.
    @Test
    void aFolderIsAddedAfterTheOthersAndSavedUnlessOneHasItsName() {
        final FolderRoot kb = new FolderRoot("KB", "/kb", "", List.of());
        final FolderRoot notes = new FolderRoot("Notes", "/n", "", List.of());
        apply(new Intent.AddFolder(kb));
        apply(new Intent.AddFolder(notes));
        assertThat(state.folders()).containsExactly(kb, notes);
        assertThat(effects).containsExactly(new Effect.SaveFolders(List.of(kb, notes)),
                new Effect.WatchRepos(List.of(kb, notes), false));

        apply(new Intent.AddFolder(notes.withName("KB")));
        assertThat(state.folders()).containsExactly(kb, notes);
        assertThat(effects).as("refused: nothing saved").doesNotHaveAnyElementsOfTypes(Effect.SaveFolders.class);
        assertThat(state.notice().level()).isEqualTo(Notice.Level.ERROR);
        assertThat(state.notice().text()).isEqualTo("A folder called KB exists");
    }

    /// Entries of a deletable folder are sent to the Trash; a folder not marked deletable, the folder itself, a path
    /// outside it and an unknown folder each move nothing and say why.
    @Test
    void entriesGoToTheTrashOnlyFromADeletableFolderAndNeverTheFolderItselfOrAPathOutside() {
        final FolderRoot pad = new FolderRoot("Scratchpad", "/s", "", List.of(), "scratchpad", true, "ALPHA.md");
        final FolderRoot kb = new FolderRoot("KB", "/kb", "ALPHA.md", List.of());
        state = state.withFolders(List.of(pad, kb));
        apply(new Intent.DeleteFiles("Scratchpad", List.of("/s/2026-10-18/a.md", "/s/2026-10-17")));
        assertThat(effects).containsExactly(new Effect.DeleteFiles(pad,
                List.of("/s/2026-10-18/a.md", "/s/2026-10-17")));

        apply(new Intent.DeleteFiles("KB", List.of("/kb/x.md")));
        assertThat(effects).as("a folder not marked deletable keeps its files")
                .doesNotHaveAnyElementsOfTypes(Effect.DeleteFiles.class);
        assertThat(state.notice().level()).isEqualTo(Notice.Level.ERROR);
        assertThat(state.notice().text()).startsWith("Folder KB keeps its files");

        apply(new Intent.DeleteFiles("Scratchpad", List.of("/s/a.md", "/s")));
        assertThat(effects).as("the folder itself: nothing moves")
                .doesNotHaveAnyElementsOfTypes(Effect.DeleteFiles.class);
        assertThat(state.notice().text()).isEqualTo("Folder Scratchpad itself stays; nothing was moved to the Trash");

        apply(new Intent.DeleteFiles("Scratchpad", List.of("/s/../kb/x.md")));
        assertThat(effects).as("a path leading outside").doesNotHaveAnyElementsOfTypes(Effect.DeleteFiles.class);
        assertThat(state.notice().text()).isEqualTo("x.md is not in folder Scratchpad; nothing was moved to the Trash");

        apply(new Intent.DeleteFiles("Gone", List.of("/g/a.md")));
        assertThat(effects).doesNotHaveAnyElementsOfTypes(Effect.DeleteFiles.class);
        assertThat(state.notice().text()).isEqualTo("No folder called Gone");
    }

    /// A `folders.json` read again replaces the folders and reads their repositories without writing the file back; the
    /// same folders change nothing.
    @Test
    void foldersJsonReadAgainReplacesTheFoldersAndWritesNothing() {
        final FolderRoot kb = new FolderRoot("KB", "/kb", "ALPHA.md", List.of());
        apply(new Intent.FoldersRead(List.of(kb)));
        assertThat(state.folders()).containsExactly(kb);
        assertThat(effects).as("the file is the user's: not written back; its repositories are read")
                .containsExactly(new Effect.WatchRepos(List.of(kb), false));
        final AppState before = state;
        apply(new Intent.FoldersRead(List.of(kb)));
        assertThat(state).as("the same folders change nothing").isSameAs(before);
    }

    /// A completion in one panel finishes its run and leaves the other panel's run queued.
    @Test
    void runsOfTwoPanelsAreIndependent() {
        apply(new Intent.RunText(P1, "SELECT 1", Target.AUTO));
        apply(new Intent.RunText(P2, "SELECT 2", Target.AUTO));
        apply(new Intent.SqlCompleted(1L, 1, -1L, false, 1, 1, 2));

        assertThat(run(P1).status()).isEqualTo(RunStatus.DONE);
        assertThat(run(P2).status()).isEqualTo(RunStatus.QUEUED);
    }

    /// Cancel emits CancelSql, marks the run cancelled, and a completion arriving after it leaves the run cancelled.
    @Test
    void cancelMarksTheRunCancelledAndIgnoresALateCompletion() {
        apply(new Intent.RunText(P1, "SELECT 1", Target.AUTO));
        apply(new Intent.SqlStarted(1L));
        apply(new Intent.CancelRun(P1));

        assertThat(effects).containsExactly(new Effect.CancelSql(1L));
        assertThat(run(P1).status()).isEqualTo(RunStatus.CANCELLED);

        apply(new Intent.SqlCompleted(1L, 5, -1L, false, 1, 1, 2));
        assertThat(run(P1).status()).isEqualTo(RunStatus.CANCELLED);
    }

    /// Progress updates the run's row count, and completion sets its final status, row count and truncation.
    @Test
    void progressCountsTheRowsAndCompletionSetsTheFinalStatus() {
        apply(new Intent.RunText(P1, "SELECT x FROM long_sequence(10)", Target.AUTO));
        apply(new Intent.SqlStarted(1L));
        apply(new Intent.SqlRows(1L, 100, 5, 7, 12));
        assertThat(run(P1).rowCount()).isEqualTo(100);
        apply(new Intent.SqlCompleted(1L, 250, -1L, true, 5, 9, 14));
        assertThat(run(P1)).extracting(SqlRun::status, SqlRun::rowCount, SqlRun::truncated)
                .containsExactly(RunStatus.DONE, 250, true);
    }

    /// A query that ran long notifies the desktop with the panel, row count and duration when it ends; a short one does
    /// not.
    @Test
    void aLongQueryNotifiesTheDesktopWhenItEnds() {
        apply(new Intent.RunText(P1, "SELECT x FROM long_sequence(10)", Target.AUTO));
        apply(new Intent.SqlStarted(1L));
        apply(new Intent.SqlCompleted(1L, 10, -1L, false, 9_000, 3_000, 12_000));
        assertThat(effects).containsExactly(new Effect.DesktopNotify("one: query finished", "10 rows in 12 s"));

        apply(new Intent.RunText(P2, "SELECT 1", Target.AUTO));
        apply(new Intent.SqlStarted(2L));
        apply(new Intent.SqlCompleted(2L, 1, -1L, false, 1, 1, 2));
        assertThat(effects).isEmpty();
    }

    /// A failed run is marked failed and its server message shows as an error notice.
    @Test
    void failureIsShownAsAnErrorNotice() {
        apply(new Intent.RunText(P1, "SELECT nope FROM t", Target.AUTO));
        apply(new Intent.SqlFailed(1L, "table does not exist [table=t]", 4));
        assertThat(run(P1).status()).isEqualTo(RunStatus.FAILED);
        assertThat(state.notice().level()).isEqualTo(Notice.Level.ERROR);
        assertThat(state.notice().text()).contains("table does not exist");
    }

    /// SQL in a panel with no connection opens and runs nothing and says the panel has no connection.
    @Test
    void sqlWithoutAConnectionIsRefused() {
        apply(new Intent.BindConnection(P1, ""));
        apply(new Intent.RunText(P1, "SELECT 1", Target.AUTO));
        assertThat(effects).noneMatch(e -> e instanceof Effect.ExecuteSql || e instanceof Effect.OpenDb);
        assertThat(state.notice().text()).contains("has no connection");
    }

    /// Text forced to SQL runs as SQL even when the classifier would read it otherwise.
    @Test
    void forcedTargetOverridesTheClassifier() {
        apply(new Intent.RunText(P1, "trades WHERE price > 1", Target.SQL));
        assertThat(effects).contains(new Effect.ExecuteSql(1L, States.LOCAL, "trades WHERE price > 1"));
    }

    /// Blank text emits nothing and raises a warning notice.
    @Test
    void blankTextRunsNothing() {
        apply(new Intent.RunText(P1, "   \n ", Target.AUTO));
        assertThat(effects).isEmpty();
        assertThat(state.notice().level()).isEqualTo(Notice.Level.WARN);
    }

    // ---- prompts and sessions

    /// A prompt on a closed session starts the session, then sends the prompt with the panel's title.
    @Test
    void promptOnClosedSessionStartsItThenSends() {
        apply(new Intent.RunText(P1, "why is it slow", Target.AUTO));

        assertThat(effects).containsExactly(new Effect.StartClaude(States.WORK),
                new Effect.SendToClaude("work", "why is it slow", "one"));
        assertThat(state.session("work").orElseThrow()).satisfies(s -> {
            assertThat(s.status()).isEqualTo(Status.OPENING);
            assertThat(s.pendingTurns()).isEqualTo(1);
            assertThat(s.isBusy()).isTrue();
        });
        assertThat(state.lowerTab()).isEqualTo(LowerTab.SESSION);
    }

    /// A prompt run from a document panel attached to the session, while another panel has the focus, is sent but
    /// leaves the lower tab as it was.
    @Test
    void aPromptRunInAPanelTheUserIsNotLookingAtLeavesTheLowerPanelAlone() {
        // a document attached to the session
        state = state.withPanel(new PanelState(P2, "two", "local", "work", true));
        apply(new Intent.SelectLowerTab(LowerTab.RESULTS));
        apply(new Intent.RunText(P2, "review the diff", Target.CLAUDE)); // P1 has the focus

        assertThat(effects).contains(new Effect.SendToClaude("work", "review the diff", "two"));
        assertThat(state.lowerTab()).isEqualTo(LowerTab.RESULTS);
    }

    /// A start reported after the user stopped the session leaves it stopped, never open.
    @Test
    void aStartReportedAfterTheStopLeavesTheSessionStopped() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.StopSession("work"));
        final Status stopped = state.session("work").orElseThrow().status();
        apply(new Intent.SessionStarted("work"));
        assertThat(state.session("work").orElseThrow().status()).isEqualTo(stopped).isNotEqualTo(Status.OPEN);
    }

    /// A panel added with a title another holds in another case is numbered (`One 2`); title checks ignore case, and a
    /// closed panel keeps its title taken.
    @Test
    void anAddedPanelNeverSharesATitleInAnyCase() {
        final PanelId readme = new PanelId("readme");
        apply(new Intent.AddPanel(readme, "One"));
        assertThat(state.panel(readme).orElseThrow().title()).isEqualTo("One 2");
        apply(new Intent.RenamePanel(P2, "ONE"));
        assertThat(state.panel(P2).orElseThrow().title()).isEqualTo("two");
        assertThat(state.titleTaken("one 2")).as("ignoring case").isTrue();
        assertThat(state.titleTaken("three")).isFalse();
        apply(new Intent.ClosePanel(P2));
        assertThat(state.titleTaken("TWO")).as("a closed panel keeps its title").isTrue();
    }

    /// Prompts from a session's own panel and from a document attached to it go to one session queue; the turn result
    /// clears busy, records the context window and notifies the desktop that the turn finished.
    @Test
    void twoPanelsSharingASessionFeedOneQueue() {
        // its own panel and a document attached to it
        state = state.withPanel(new PanelState(P2, "two", "local", "work", true));
        apply(new Intent.RunText(P1, "first", Target.CLAUDE));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P2, "second", Target.CLAUDE));
        assertThat(effects).containsExactly(new Effect.SendToClaude("work", "second", "two"));
        assertThat(state.session("work").orElseThrow().pendingTurns()).isEqualTo(2);

        // Claude Code folds a prompt sent mid-turn into the running turn and reports what stays queued
        apply(new Intent.SessionTurnEnded("work", 0, 0.12, 40_000L, 200_000L, false, ""));
        assertThat(state.session("work").orElseThrow().isBusy()).isFalse();
        assertThat(state.session("work").orElseThrow().contextWindow()).isEqualTo(200_000L);
        assertThat(effects).containsExactly(new Effect.DesktopNotify("work", "Turn finished"));
    }

    /// A turn that hands work to a background agent finishes nothing and leaves the session waiting on it; when the
    /// agent ends the session is returning, the reading turn it starts counts as busy, its end notifies once, and the
    /// extra result after the report notifies nothing.
    @Test
    void aSessionWaitsOnBackgroundWorkUntilItEndsAndTheTurnItStartsCountsAsRunning() {
        final BackgroundTask agent = new BackgroundTask("a1", "local_agent", "review agent", 0L);
        apply(new Intent.RunText(P1, "review it in the background", Target.CLAUDE));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SessionTasksChanged("work", List.of(agent)));
        apply(new Intent.SessionTurnEnded("work", 0, 0.12, 40_000L, 200_000L, false, ""));
        final SessionState waiting = state.session("work").orElseThrow();
        assertThat(waiting.isBusy()).isFalse();
        assertThat(waiting.isWaiting()).isTrue();
        assertThat(waiting.waitingFor()).isEqualTo("review agent");
        assertThat(effects).as("handing work to the background finishes nothing")
                .noneMatch(Effect.DesktopNotify.class::isInstance);

        // the agent ends; Claude Code starts a turn of its own to read its report
        clock.advance(60_000);
        apply(new Intent.SessionTasksChanged("work", List.of()));
        final SessionState returned = state.session("work").orElseThrow();
        assertThat(returned.isWaiting()).isFalse();
        assertThat(returned.isReturning(clock.millis() + 1_000, 15_000))
                .as("returned, the reading turn not started yet").isTrue();
        apply(new Intent.SessionTurnRunning("work"));
        final SessionState reading = state.session("work").orElseThrow();
        assertThat(reading.isBusy()).as("a turn comando did not send runs too").isTrue();
        assertThat(reading.isReturning(clock.millis(), 15_000)).isFalse();
        assertThat(reading.turnStartedMillis()).isEqualTo(clock.millis());

        apply(new Intent.SessionTurnEnded("work", 0, 0.20, 50_000L, 200_000L, false, ""));
        assertThat(state.session("work").orElseThrow().isBusy()).isFalse();
        assertThat(effects).containsExactly(new Effect.DesktopNotify("work", "Turn finished"));

        // Claude Code sends one more result after a background agent's report, with no model call: it finished nothing
        apply(new Intent.SessionTurnEnded("work", 0, 0.20, 50_000L, 200_000L, false, ""));
        assertThat(effects).noneMatch(Effect.DesktopNotify.class::isInstance);
    }

    /// A question answered while an older background build runs on is a finished turn of its own, notified, while the
    /// session still waits on the build.
    @Test
    void aLaterTurnThatEndsWhileOlderBackgroundWorkRunsOnIsFinished() {
        final BackgroundTask build = new BackgroundTask("b1", "local_bash", "build in the background", 0L);
        apply(new Intent.RunText(P1, "start the build in the background", Target.CLAUDE));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SessionTasksChanged("work", List.of(build)));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 10_000L, 200_000L, false, ""));
        assertThat(effects).as("the hand-off turn").noneMatch(Effect.DesktopNotify.class::isInstance);

        // a question while the build runs on: its answer is an outcome of its own
        apply(new Intent.RunText(P1, "what does the build do?", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.2, 12_000L, 200_000L, false, ""));
        assertThat(state.session("work").orElseThrow().isWaiting()).as("the build still runs").isTrue();
        assertThat(state.session("work").orElseThrow().isAwaitingHandOff()).isFalse();
        assertThat(effects).containsExactly(new Effect.DesktopNotify("work", "Turn finished"));
    }

    /// A tool call inside a running turn leaves the pending count as it was, background tasks keep the time first heard
    /// of and are named by count, and the process's exit ends them all.
    @Test
    void aCallInARunningTurnLeavesItsCountAndAnExitEndsTheBackgroundWork() {
        apply(new Intent.RunText(P1, "first", Target.CLAUDE));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "second", Target.CLAUDE));
        apply(new Intent.SessionTurnRunning("work"));
        assertThat(state.session("work").orElseThrow().pendingTurns()).isEqualTo(2);

        final BackgroundTask build = new BackgroundTask("b1", "local_bash", "build in the background", 0L);
        final long first = clock.millis();
        apply(new Intent.SessionTasksChanged("work", List.of(build)));
        clock.advance(5_000);
        apply(new Intent.SessionTasksChanged("work", List.of(build, new BackgroundTask("b2", "local_bash", "", 0L))));
        final SessionState two = state.session("work").orElseThrow();
        assertThat(two.tasks()).extracting(BackgroundTask::startedMillis)
                .as("a task keeps the time it was first heard of")
                .containsExactly(first, first + 5_000);
        assertThat(two.waitingFor()).isEqualTo("2 background tasks");

        apply(new Intent.SessionExited("work", 0, ""));
        assertThat(state.session("work").orElseThrow().tasks()).as("the process's tasks end with it").isEmpty();
        assertThat(state.session("work").orElseThrow().isWaiting()).isFalse();
    }

    /// A turn's first message gives the session's own model and effort (a `/model` or `/effort` typed in the prompt
    /// shows); its later messages give what the turn runs at (a skill's `effort` lasts the rest of the turn), which the
    /// turn's end drops, leaving the session's own; the last activity's time is left as it was.
    @Test
    void whatATurnRunsAtShowsUntilItEndsAndItsFirstMessageGivesTheSessionsOwn() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionInit("work", new SessionInfo("abc", "claude-opus-5-5", "/tmp", "2.1.310", "default",
                List.of(), "medium")));
        final long activity = state.session("work").orElseThrow().lastActivityMillis();
        clock.advance(5_000);

        apply(new Intent.SessionRanAt("work", "claude-sonnet-5-5", "low", true));
        final SessionInfo first = state.session("work").orElseThrow().info();
        assertThat(List.of(first.model(), first.reportedEffort(), first.turnModel(), first.turnEffort()))
                .containsExactly("claude-sonnet-5-5", "low", "claude-sonnet-5-5", "low");
        assertThat(first.effort()).as("the settings' base stays").isEqualTo("medium");
        assertThat(state.session("work").orElseThrow().lastActivityMillis()).isEqualTo(activity);

        apply(new Intent.SessionRanAt("work", "claude-sonnet-5-5", "high", false));
        final SessionInfo raised = state.session("work").orElseThrow().info();
        assertThat(List.of(raised.reportedEffort(), raised.turnEffort())).as("raised for the turn only")
                .containsExactly("low", "high");

        apply(new Intent.SessionTurnEnded("work", 0, 0.12, 40_000L, 200_000L, false, ""));
        final SessionInfo ended = state.session("work").orElseThrow().info();
        assertThat(List.of(ended.model(), ended.reportedEffort(), ended.turnModel(), ended.turnEffort()))
                .containsExactly("claude-sonnet-5-5", "low", "", "");
    }

    /// The init event records the conversation id with start mode RESUME, opens the session and saves sessions once;
    /// the same init again saves nothing.
    @Test
    void initRecordsTheConversationIdSoTheNextStartResumes() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionInit("work", new SessionInfo("abc-123", "claude-haiku-5-5", "/tmp", "2.1.296",
                "default",
                List.of("interrupt_receipt_v1"))));

        final SessionSpec spec = state.session("work").orElseThrow().spec();
        assertThat(spec.claudeSessionId()).isEqualTo("abc-123");
        assertThat(spec.startMode()).isEqualTo(StartMode.RESUME);
        assertThat(state.session("work").orElseThrow().status()).isEqualTo(Status.OPEN);
        assertThat(effects).singleElement().isInstanceOf(Effect.SaveSessions.class);

        // the same init again changes nothing that needs saving
        apply(new Intent.SessionInit("work", state.session("work").orElseThrow().info()));
        assertThat(effects).isEmpty();
    }

    /// A prompt to a session goes to its own panel, the one created with it, even when the user has focused another
    /// panel (record 121: an agent's session_new with a first prompt); a session without an open panel gets an error
    /// notice.
    @Test
    void aPromptToASessionGoesToItsOwnPanelWhateverIsFocused() {
        apply(new Intent.SaveSession("", SessionSpec.fresh("alpha", "/tmp").withCreatedBy("lead")));
        final PanelId own = state.homePanel("alpha").orElseThrow().id();
        apply(new Intent.FocusPanel(P1));
        apply(new Intent.PromptSession("alpha", "[from session lead]\nwrite it", "lead"));
        assertThat(effects).anySatisfy(e -> assertThat(e).isInstanceOfSatisfying(Effect.EditPanelText.class,
                t -> assertThat(t.panel()).isEqualTo(own)));
        assertThat(effects).noneSatisfy(e -> assertThat(e).isInstanceOfSatisfying(Effect.EditPanelText.class,
                t -> assertThat(t.panel()).isEqualTo(P1)));
        assertThat(effects).anySatisfy(e -> assertThat(e).isInstanceOf(Effect.StartClaude.class));
        assertThat(effects).as("delivered by its sender").anySatisfy(e -> assertThat(e)
                .isInstanceOfSatisfying(Effect.SendToClaude.class, c -> assertThat(c.delivered()).isTrue()));
        assertThat(state.notice().level()).isNotEqualTo(Notice.Level.ERROR);

        apply(new Intent.RunText(own, "[from session lead]\nwrite it", Target.CLAUDE));
        assertThat(effects).as("the user's own, the same header typed").anySatisfy(e -> assertThat(e)
                .isInstanceOfSatisfying(Effect.SendToClaude.class, c -> assertThat(c.delivered()).isFalse()));

        apply(new Intent.PromptSession("nobody", "hi", "lead"));
        assertThat(state.notice().level()).isEqualTo(Notice.Level.ERROR);
        assertThat(state.notice().text()).contains("no open panel");
    }

    /// A session made to only plan (record 189) starts in plan mode, and an edit from the form, which has no permission
    /// mode, keeps it: an edit never lifts it.
    @Test
    void aSessionThatOnlyPlansKeepsItThroughAnEdit() {
        final SessionSpec plans = SessionSpec.fresh("consult-main@b", "/tmp").withPlanMode(true);
        apply(new Intent.SaveSession("", plans));
        apply(new Intent.SaveSession("consult-main@b", SessionSpec.fresh("consult-main@b", "/tmp").withModel("haiku")));
        assertThat(state.session("consult-main@b").orElseThrow().spec().planMode()).as("kept by the edit").isTrue();
        apply(new Intent.StartSession("consult-main@b"));
        assertThat(effects).anySatisfy(e -> assertThat(e).isInstanceOfSatisfying(Effect.StartClaude.class,
                c -> assertThat(c.spec().planMode()).isTrue()));
    }

    /// An imported conversation starts in FORK mode, and its first init records the fork's id with RESUME.
    @Test
    void anImportedConversationForksOnceThenResumesTheFork() {
        apply(new Intent.SaveSession("", SessionSpec.imported("old", "/tmp", "terminal-1")));
        assertThat(state.session("old").orElseThrow().spec().startMode()).isEqualTo(StartMode.FORK);

        apply(new Intent.StartSession("old"));
        apply(new Intent.SessionInit("old", new SessionInfo("fork-2", "claude-haiku-5-5", "/tmp", "2.1.296", "default",
                List.of())));

        final SessionSpec spec = state.session("old").orElseThrow().spec();
        assertThat(spec.claudeSessionId()).isEqualTo("fork-2");
        assertThat(spec.startMode()).isEqualTo(StartMode.RESUME);
    }

    /// Cancel in a panel with no SQL running interrupts its busy session.
    @Test
    void cancelInterruptsABusySessionWhenNoSqlRuns() {
        apply(new Intent.RunText(P1, "a long task", Target.CLAUDE));
        apply(new Intent.CancelRun(P1));
        assertThat(effects).containsExactly(new Effect.InterruptClaude("work"));
    }

    /// An unexpected exit marks the session failed and denies each waiting approval with `session ended`.
    @Test
    void unexpectedExitFailsTheSessionAndDeniesItsApprovals() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        final Approval a = new Approval(7L, "work", ApprovalKind.TOOL, "Bash", "{}", "rm -rf build", 1L);
        apply(new Intent.ApprovalRequested(a));
        apply(new Intent.SessionExited("work", 1, "boom"));

        assertThat(state.session("work").orElseThrow().status()).isEqualTo(Status.FAILED);
        assertThat(state.approvals()).isEmpty();
        assertThat(effects).containsExactly(new Effect.ResolveApproval(a, new ApprovalDecision.Deny("session ended")),
                new Effect.DesktopNotify("comando", "Session work exited [code=1] boom"));
    }

    /// A connection opened after the user asked to close it stays closing, emits nothing, and ends closed.
    @Test
    void anOpenThatCompletesAfterCloseDoesNotReopen() {
        apply(new Intent.OpenConnection("local"));
        apply(new Intent.CloseConnection("local"));
        assertThat(state.connection("local").orElseThrow().status()).isEqualTo(Status.CLOSING);
        apply(new Intent.ConnectionOpened("local"));
        assertThat(effects).isEmpty();
        apply(new Intent.ConnectionClosed("local"));
        assertThat(state.connection("local").orElseThrow().status()).isEqualTo(Status.CLOSED);
    }

    /// A prompt to a session that is stopping emits nothing and says the session is stopping, so the text is not
    /// silently lost.
    @Test
    void aPromptToAStoppingSessionIsRefusedNotLost() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.StopSession("work"));
        apply(new Intent.RunText(P1, "go on", Target.CLAUDE));
        assertThat(effects).isEmpty();
        assertThat(state.session("work").orElseThrow().status()).isEqualTo(Status.CLOSING);
        assertThat(state.notice().text()).contains("is stopping");
    }

    /// Removing a session clears its waiting approvals, denying them.
    @Test
    void removingASessionDeniesItsWaitingApprovals() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        final Approval a = new Approval(8L, "work", ApprovalKind.TOOL, "Bash", "{}", "ls", 1L);
        apply(new Intent.ApprovalRequested(a));
        apply(new Intent.RemoveSession("work"));
        assertThat(state.approvals()).isEmpty();
        assertThat(effects).contains(new Effect.ResolveApproval(a, new ApprovalDecision.Deny("session removed")));
    }

    /// A turn that ends while background work still runs keeps every approval card, since that work may still be
    /// asking.
    @Test
    void aTurnThatEndsWhileBackgroundWorkRunsKeepsEveryCard() {
        apply(new Intent.RunText(P1, "review the change in the background", Target.CLAUDE));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SessionTasksChanged("work",
                List.of(new BackgroundTask("a1", "local_agent", "review agent", 0L))));
        // the background agent asks to write while the turn that started it ends
        final Approval write = new Approval(9L, "work", ApprovalKind.SQL_WRITE, "db_run_sql", "{}", "DELETE", 1L);
        apply(new Intent.ApprovalRequested(write));
        apply(new Intent.SessionTurnEnded("work", 0, 0.40, 30_000L, 200_000L, false, ""));
        assertThat(state.approvals()).as("the work that may have asked still runs: no card is missed")
                .containsExactly(write);
        assertThat(effects).noneMatch(Effect.ResolveApproval.class::isInstance);
    }

    /// A terminal card still waiting when its turn ends with nothing queued is withdrawn, as a statement card is: an
    /// Allow after the fact would type into whatever the shell then runs (record 148).
    @Test
    void aTurnThatEndsWithdrawsItsTerminalCard() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "log in to GitHub", Target.CLAUDE));
        final Approval typing = new Approval(11L, "work", ApprovalKind.TERMINAL, "terminal_send",
                "{\"text\":\"gh auth refresh\"}", "one", 1L);
        apply(new Intent.ApprovalRequested(typing));
        apply(new Intent.SessionTurnEnded("work", 0, 0.10, 10_000L, 200_000L, true, "interrupted"));
        assertThat(state.approvals()).isEmpty();
        assertThat(effects).contains(new Effect.ResolveApproval(typing, new ApprovalDecision.Deny("the turn ended")));
    }

    /// A turn that ends with nothing queued denies its own cards with `the turn ended`, keeps a background task's card,
    /// and keeps the cost and context tokens already known.
    @Test
    void aTurnThatEndsWithNothingQueuedWithdrawsItsCardsAndKeepsKnownUsage() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "delete the rows", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.40, 30_000L, 200_000L, false, ""));
        apply(new Intent.RunText(P1, "again", Target.CLAUDE));
        final Approval a = new Approval(9L, "work", ApprovalKind.SQL_WRITE, "db_run_sql", "{}", "DELETE", 1L);
        apply(new Intent.ApprovalRequested(a));
        final Approval background = new Approval(10L, "work", ApprovalKind.TOOL, "Bash", "{}", "ls", 1L);
        apply(new Intent.ApprovalRequested(background));

        // interrupted: the result arrives with nothing queued while the cards still wait; the statement card goes, a
        // tool card may belong to a background agent and stays until Claude Code cancels its call
        apply(new Intent.SessionTurnEnded("work", 0, 0.55, 31_000L, 200_000L, true, "interrupted"));
        assertThat(state.approvals()).containsExactly(background);
        assertThat(effects).contains(new Effect.ResolveApproval(a, new ApprovalDecision.Deny("the turn ended")));

        // a turn end with unknown usage (the process was gone) keeps what was known
        apply(new Intent.SessionTurnEnded("work", 0, -1.0, -1L, 0L, true, "session not running"));
        assertThat(state.session("work").orElseThrow().costUsd()).isEqualTo(0.55);
        assertThat(state.session("work").orElseThrow().contextTokens()).isEqualTo(31_000L);

        // a model call mid-turn, or a stored conversation loaded, reports the context at once; an unknown window keeps
        // the known one (record 120)
        apply(new Intent.SessionContext("work", 45_000L, 0L));
        assertThat(state.session("work").orElseThrow().contextTokens()).isEqualTo(45_000L);
        assertThat(state.session("work").orElseThrow().contextWindow()).isEqualTo(200_000L);
        apply(new Intent.SessionContext("work", -1L, 1_000_000L));
        assertThat(state.session("work").orElseThrow().contextTokens()).isEqualTo(45_000L);
        assertThat(state.session("work").orElseThrow().contextWindow()).isEqualTo(1_000_000L);
        apply(new Intent.SessionContext("nobody", 1L, 1L));
        assertThat(effects).isEmpty();
    }

    /// A fresh start of a stopped session clears its conversation id, saves the spec with mode NEW before starting, and
    /// says the previous conversation can be imported; a running session keeps its conversation; the next init resumes
    /// the new one.
    @Test
    void aFreshStartLeavesTheConversationBehindAndSavesThatFirst() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SessionInit("work", new SessionInfo("conv-1", "opus", "/w", "2.1", "", List.of())));
        assertThat(state.session("work").orElseThrow().spec().claudeSessionId()).isEqualTo("conv-1");

        apply(new Intent.StartFresh("work"));
        assertThat(effects).as("a running session keeps its conversation; the button is hidden then").isEmpty();

        apply(new Intent.StopSession("work"));
        apply(new Intent.SessionExited("work", 0, ""));
        apply(new Intent.StartFresh("work"));
        final SessionSpec spec = state.session("work").orElseThrow().spec();
        assertThat(spec.claudeSessionId()).isEmpty();
        assertThat(spec.startMode()).isEqualTo(StartMode.NEW);
        assertThat(state.session("work").orElseThrow().status()).isEqualTo(Status.OPENING);
        assertThat(effects).containsExactly(new Effect.SaveSessions(List.of(spec)), new Effect.StartClaude(spec));
        assertThat(state.notice().text()).isEqualTo("Session work: new conversation; the previous one (conv-1) can be "
                + "imported again");

        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SessionInit("work", new SessionInfo("conv-2", "opus", "/w", "2.1", "", List.of())));
        assertThat(state.session("work").orElseThrow().spec().claudeSessionId()).isEqualTo("conv-2");
        assertThat(state.session("work").orElseThrow().spec().startMode()).isEqualTo(StartMode.RESUME);
    }

    /// A checkpoint sends the session's command as a prompt from its panel, counting a turn; a session with no panel
    /// says to open one, a closed own panel still runs it, and an emptied command sends nothing.
    @Test
    void aCheckpointRunsTheSessionsCommandAsAPromptFromItsPanel() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.Checkpoint("work"));
        assertThat(effects).contains(new Effect.SendToClaude("work", "/reflect", state.panel(P1).orElseThrow()
                .title()));
        assertThat(state.session("work").orElseThrow().pendingTurns()).isEqualTo(1);

        // an imported session never opened has no panel
        state = state.withSessions(List.of(state.session("work").orElseThrow(),
                SessionState.closed(SessionSpec.imported("old", "/tmp", "abc"))));
        apply(new Intent.Checkpoint("old"));
        assertThat(effects).as("no panel: nowhere to run it").doesNotHaveAnyElementsOfTypes(Effect.SendToClaude.class);
        assertThat(state.notice().text()).isEqualTo("Session old has no panel; open it to send /reflect");

        apply(new Intent.ClosePanel(P1));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 1_000L, 200_000L, false, ""));
        apply(new Intent.Checkpoint("work"));
        assertThat(effects).as("its own panel closed: it runs from there")
                .contains(new Effect.SendToClaude("work", "/reflect", "one"));
        apply(new Intent.ReopenPanel(P1));
        apply(new Intent.SaveSession("work", state.session("work").orElseThrow().spec().restarted()));
        final SessionSpec silent = new SessionSpec("work", state.session("work").orElseThrow().spec().workDir(), "", "",
                0.0, "",
                StartMode.NEW, "", "");
        apply(new Intent.SaveSession("work", silent));
        apply(new Intent.Checkpoint("work"));
        assertThat(effects).as("an emptied command sends nothing").isEmpty();
    }

    /// A session falls due its checkpoint once a turn ends with its context at the threshold (40 % of the window, not
    /// 39 %), the turn its automatic checkpoint runs at, which clears it; while that checkpoint cannot run (a prompt
    /// is queued) the session stays due until the command is sent, typed counting as the button. After a compaction the
    /// next crossing makes it due and runs the automatic checkpoint at once. Without a threshold no session falls due.
    @Test
    void aSessionIsDueItsCheckpointPastTheThresholdUntilTheCommandIsSent() {
        reducer = new Reducer(clock, () -> 40);
        final String title = state.panel(P1).orElseThrow().title();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "go", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 390_000L, 1_000_000L, false, ""));
        assertThat(state.session("work").orElseThrow().reflection().due()).as("39 % of the window").isFalse();

        apply(new Intent.RunText(P1, "more", Target.CLAUDE));
        apply(new Intent.RunText(P1, "queued", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 400_000L, 1_000_000L, false, ""));
        assertThat(state.session("work").orElseThrow().reflection().due()).as("40 %").isTrue();
        assertThat(effects).as("a prompt queued: the automatic checkpoint waits")
                .doesNotHaveAnyElementsOfTypes(Effect.SendToClaude.class);

        // typed in the panel, it counts as the button would
        apply(new Intent.RunText(P1, "/reflect", Target.AUTO));
        assertThat(state.session("work").orElseThrow().reflection().due()).isFalse();
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 410_000L, 1_000_000L, false, ""));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 420_000L, 1_000_000L, false, ""));
        assertThat(state.session("work").orElseThrow().reflection().due()).as("already past it at the checkpoint")
                .isFalse();

        apply(new Intent.RunText(P1, "/compact", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 30_000L, 1_000_000L, false, ""));
        apply(new Intent.RunText(P1, "a long task", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 450_000L, 1_000_000L, false, ""));
        assertThat(effects).as("crossed again after the compaction: the automatic checkpoint at once")
                .contains(new Effect.SendToClaude("work", "/reflect --auto", title));
        assertThat(state.session("work").orElseThrow().reflection().due()).as("sent, so no longer due").isFalse();

        reducer = new Reducer(clock);
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 450_000L, 1_000_000L, false, "## Reflected"));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 20_000L, 1_000_000L, false, ""));
        apply(new Intent.RunText(P1, "huge", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 900_000L, 1_000_000L, false, ""));
        assertThat(state.session("work").orElseThrow().reflection().due())
                .as("a test's reducer, no threshold: never due").isFalse();
    }

    /// The window's threshold is at least 10 % and at most the whole window (Miguel's decision D3: no off): a setting
    /// of 0 or 5 makes a session due at 10 % of its window and not at 9 %, one of 150 at the full window.
    @Test
    void theWindowsThresholdIsAtLeastTenPercentAndAtMostTheWholeWindow() {
        final AtomicInteger setting = new AtomicInteger(0);
        reducer = new Reducer(clock, setting::get);
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        for (final int percent : new int[]{0, 5}) {
            setting.set(percent);
            apply(new Intent.RunText(P1, "/compact", Target.CLAUDE));
            apply(new Intent.SessionTurnEnded("work", 0, 0.1, 10_000L, 1_000_000L, false, ""));
            apply(new Intent.RunText(P1, "go", Target.CLAUDE));
            apply(new Intent.SessionTurnEnded("work", 0, 0.1, 90_000L, 1_000_000L, false, ""));
            assertThat(state.session("work").orElseThrow().reflection().due()).as(percent + ": 9 %").isFalse();
            apply(new Intent.RunText(P1, "more", Target.CLAUDE));
            apply(new Intent.SessionTurnEnded("work", 1, 0.1, 100_000L, 1_000_000L, false, ""));
            assertThat(state.session("work").orElseThrow().reflection().due()).as(percent + ": 10 %").isTrue();
            apply(new Intent.RunText(P1, "/reflect", Target.AUTO));
        }
        setting.set(150);
        apply(new Intent.RunText(P1, "/compact", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 10_000L, 1_000_000L, false, ""));
        apply(new Intent.RunText(P1, "go", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 999_999L, 1_000_000L, false, ""));
        assertThat(state.session("work").orElseThrow().reflection().due()).as("150: below the whole window").isFalse();
        apply(new Intent.RunText(P1, "more", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 1_000_000L, 1_000_000L, false, ""));
        assertThat(state.session("work").orElseThrow().reflection().due()).as("150: the whole window").isTrue();
    }

    /// [Reducer#isCheckpoint] matches the command alone or with arguments, padded; a longer word, the command inside
    /// text, and an empty command do not match.
    @Test
    void aCheckpointIsTheCommandAloneOrWithArguments() {
        assertThat(Reducer.isCheckpoint("/reflect", "/reflect")).isTrue();
        assertThat(Reducer.isCheckpoint("  /reflect now\n", "/reflect")).isTrue();
        assertThat(Reducer.isCheckpoint("/reflections", "/reflect")).isFalse();
        assertThat(Reducer.isCheckpoint("please /reflect", "/reflect")).isFalse();
        assertThat(Reducer.isCheckpoint("/reflect", "")).isFalse();
    }

    /// A session command such as `/compact` is sent as a prompt from the session's panel, counting a turn; a session
    /// with no panel sends nothing and says to open one.
    @Test
    void aSessionCommandRunsAsAPromptFromTheSessionsPanel() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SessionCommand("work", "/compact"));
        assertThat(effects).contains(new Effect.SendToClaude("work", "/compact", state.panel(P1).orElseThrow()
                .title()));
        assertThat(state.session("work").orElseThrow().pendingTurns()).isEqualTo(1);

        state = state.withSessions(List.of(state.session("work").orElseThrow(),
                SessionState.closed(SessionSpec.imported("old", "/tmp", "abc"))));
        apply(new Intent.SessionCommand("old", "/compact"));
        assertThat(effects).doesNotHaveAnyElementsOfTypes(Effect.SendToClaude.class);
        assertThat(state.notice().text()).isEqualTo("Session old has no panel; open it to send /compact");
    }

    /// After the conversation is cleared, the new conversation id is followed with RESUME, its reflection starts fresh,
    /// its context is unknown again while the window stays known, the sessions are saved once, and the notice names the
    /// previous conversation as importable.
    @Test
    void aClearedConversationIsFollowedSavedAndNamedAsImportable() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SessionInit("work", new SessionInfo("conv-1", "opus", "/w", "2.1", "", List.of())));
        reducer = new Reducer(clock, () -> 40);
        apply(new Intent.RunText(P1, "go", Target.CLAUDE));
        apply(new Intent.RunText(P1, "queued", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 700_000L, 1_000_000L, false, ""));
        assertThat(state.session("work").orElseThrow().reflection().due()).isTrue();

        // /clear: the same process reports a new conversation
        apply(new Intent.SessionInit("work", new SessionInfo("conv-2", "opus", "/w", "2.1", "", List.of())));
        final SessionState x = state.session("work").orElseThrow();
        assertThat(x.spec().claudeSessionId()).isEqualTo("conv-2");
        assertThat(x.spec().startMode()).isEqualTo(StartMode.RESUME);
        assertThat(x.reflection()).as("a new conversation has nothing to reflect on").isEqualTo(Reflection.FRESH);
        assertThat(x.contextTokens()).as("the old conversation's context is gone with it").isZero();
        assertThat(x.contextWindow()).as("the model's window is the same").isEqualTo(1_000_000L);
        assertThat(effects).singleElement().isInstanceOf(Effect.SaveSessions.class);
        assertThat(state.notice().text()).isEqualTo("Session work: new conversation; the previous one (conv-1) can be "
                + "imported again");
    }

    /// The checkpoint button compacts the conversation once its turn has finished: `/compact` goes out as a prompt from
    /// the session's panel (a turn of its own, so the checkpoint's end does not notify), nothing is cleared or carried,
    /// and the compaction's end notifies once.
    @Test
    void theCheckpointButtonCompactsTheConversationOnceItsTurnHasFinished() {
        final String title = state.panel(P1).orElseThrow().title();
        final String summary = "## Reflected\nSession log and memory written.";
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SessionInit("work", new SessionInfo("conv-1", "opus", "/w", "2.1", "", List.of())));
        apply(new Intent.Checkpoint("work"));
        assertThat(effects).contains(new Effect.SendToClaude("work", "/reflect", title));
        assertThat(state.session("work").orElseThrow().checkpointCompacts()).isTrue();

        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 700_000L, 1_000_000L, false, "", "  " + summary + "\n"));
        final SessionState x = state.session("work").orElseThrow();
        assertThat(x.checkpointCompacts()).isFalse();
        assertThat(x.spec().carried()).as("nothing carried: the compaction keeps the conversation").isEmpty();
        assertThat(x.pendingTurns()).as("the compaction is a turn").isEqualTo(1);
        assertThat(effects).containsExactly(new Effect.SendToClaude("work", SessionSpec.COMPACT_COMMAND, title))
                .as("the turn that compacts notifies, once").doesNotHaveAnyElementsOfTypes(Effect.DesktopNotify.class);

        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 40_000L, 1_000_000L, false, "", ""));
        assertThat(effects).containsExactly(new Effect.DesktopNotify("work", "Turn finished"));
        assertThat(state.session("work").orElseThrow().spec().claudeSessionId()).as("the same conversation")
                .isEqualTo("conv-1");

        apply(new Intent.RunText(P1, "go on", Target.CLAUDE));
        assertThat(effects).as("the next prompt goes plain")
                .containsExactly(new Effect.SendToClaude("work", "go on", title));
    }

    /// The conversation is kept when the user prompts after the checkpoint, when its turn fails or is interrupted, when
    /// it gives no summary (saying so), when the command was typed, and when the process ends during it.
    @Test
    void theCheckpointKeepsTheConversationWhenTheUserGoesOnItFailsOrGivesNoSummary() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));

        apply(new Intent.Checkpoint("work"));
        // the window offers no prompt while the checkpoint runs (record 130); one another session sends queues
        apply(new Intent.PromptSession("work", "wait, one more thing", "lead"));
        assertThat(state.session("work").orElseThrow().checkpointCompacts()).as("a prompt after it: the user goes on")
                .isFalse();
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 9_000L, 1_000_000L, false, "", "summary"));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, false, "", "done"));
        assertNoCompaction();

        apply(new Intent.Checkpoint("work"));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, true, "rate limited"));
        assertNoCompaction();
        assertThat(state.session("work").orElseThrow().checkpointCompacts()).isFalse();

        apply(new Intent.Checkpoint("work"));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, true, "interrupted"));
        assertNoCompaction();
        assertThat(state.notice().text()).isEqualTo("work: interrupted");

        apply(new Intent.Checkpoint("work"));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, false, "", " "));
        assertNoCompaction();
        assertThat(state.notice().text()).isEqualTo("work: the checkpoint ended without a summary; the conversation is "
                + "kept");

        apply(new Intent.RunText(P1, "/reflect", Target.CLAUDE));
        assertThat(state.session("work").orElseThrow().checkpointCompacts()).as("typed, it is a prompt like any other")
                .isFalse();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, false, "", "summary"));
        assertNoCompaction();

        apply(new Intent.Checkpoint("work"));
        apply(new Intent.SessionExited("work", 1, "killed"));
        assertThat(state.session("work").orElseThrow().checkpointCompacts()).as("its turn ended with the process")
                .isFalse();
        assertNoCompaction();
    }

    /// A checkpoint queued behind a prompt does not compact when the prompt's turn ends, only after its own.
    @Test
    void aCheckpointQueuedBehindAPromptCompactsAfterItsOwnTurn() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "go", Target.CLAUDE));
        apply(new Intent.Checkpoint("work"));
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 9_000L, 1_000_000L, false, "", "gone"));
        assertNoCompaction();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, false, "", "the summary"));
        assertThat(effects).contains(new Effect.SendToClaude("work", SessionSpec.COMPACT_COMMAND, state.panel(P1)
                .orElseThrow().title()));
    }

    /// A summary an earlier checkpoint carried (record 86) outlives the session form, which has no such field; a
    /// checkpoint before the next prompt has nothing new to compact and keeps it; the next prompt that is not a command
    /// takes it with it once.
    @Test
    void aCarriedSummaryOutlivesTheSessionFormAndACheckpointBeforeTheNextPrompt() {
        final String title = state.panel(P1).orElseThrow().title();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        state = state.withSession(state.session("work").orElseThrow().withSpec(state.session("work").orElseThrow()
                .spec().withCarried("the summary")));

        final SessionSpec edited = SessionKind.INSTANCE.fromAttributes(
                SessionKind.INSTANCE.toAttributes(state.session("work").orElseThrow().spec()
                .withModel("opus")));
        assertThat(edited.carried()).as("the form has no such field").isEmpty();
        apply(new Intent.SaveSession("work", edited));
        assertThat(state.session("work").orElseThrow().spec().carried()).isEqualTo("the summary");
        assertThat(state.session("work").orElseThrow().spec().model()).isEqualTo("opus");

        apply(new Intent.Checkpoint("work"));
        assertThat(state.session("work").orElseThrow().checkpointCompacts()).as("nothing new to compact").isFalse();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, false, "", "nothing to reflect on"));
        assertNoCompaction();
        assertThat(state.session("work").orElseThrow().spec().carried()).isEqualTo("the summary");

        apply(new Intent.RunText(P1, "go on", Target.CLAUDE));
        final SessionSpec spec = state.session("work").orElseThrow().spec();
        assertThat(spec.carried()).isEmpty();
        assertThat(effects).containsExactly(new Effect.SendToClaude("work", "go on", title,
                Reducer.preface("the summary")),
                new Effect.SaveSessions(List.of(spec)));
    }

    /// With a threshold, a turn that ends at or above it runs the session's checkpoint from its panel, and its end
    /// `/compact`, as the button does; once per crossing: a later turn still above it runs nothing, a turn that ends
    /// below it re-arms, and the next crossing runs it again. Without a threshold nothing runs.
    @Test
    void aTurnThatEndsAtTheThresholdRunsTheCheckpointThenCompactsOncePerCrossing() {
        reducer = new Reducer(clock, () -> 40);
        final String title = state.panel(P1).orElseThrow().title();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "go", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 399_999L, 1_000_000L, false, "", "below"));
        assertThat(effects).containsExactly(new Effect.DesktopNotify("work", "Turn finished"));

        apply(new Intent.RunText(P1, "more", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 400_000L, 1_000_000L, false, "", "at it"));
        assertThat(effects).as("at the threshold: the checkpoint, and no notice of the turn yet")
                .containsExactly(new Effect.SendToClaude("work", "/reflect --auto", title));
        final SessionState x = state.session("work").orElseThrow();
        assertThat(List.of(x.pendingTurns(), x.checkpointCompacts(), x.checkpointArmed()))
                .containsExactly(1, true, false);

        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 420_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(effects).as("then /compact").containsExactly(new Effect.SendToClaude("work",
                SessionSpec.COMPACT_COMMAND, title));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 420_000L, 1_000_000L, false, "", ""));
        assertThat(effects).as("the compaction's turn: the session carries on")
                .containsExactly(new Effect.SendToClaude("work", Reducer.CONTINUE_PROMPT, title));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 420_000L, 1_000_000L, false, "", "carried on"));
        assertThat(effects).as("the carry-on turn, still reporting the old size: nothing more")
                .containsExactly(new Effect.DesktopNotify("work", "Turn finished"));
        apply(new Intent.RunText(P1, "on", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 450_000L, 1_000_000L, false, "", "still above"));
        assertThat(effects).as("the same crossing: once")
                .containsExactly(new Effect.DesktopNotify("work", "Turn finished"));

        apply(new Intent.RunText(P1, "after the compaction", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 50_000L, 1_000_000L, false, "", "below again"));
        assertThat(state.session("work").orElseThrow().checkpointArmed()).as("re-armed below the threshold").isTrue();
        apply(new Intent.RunText(P1, "a long task", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 401_000L, 1_000_000L, false, "", "crossed again"));
        assertThat(effects).as("the next crossing").containsExactly(new Effect.SendToClaude("work", "/reflect --auto",
                title));

        reducer = new Reducer(clock);
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 401_000L, 1_000_000L, false, "", "reflected"));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 30_000L, 1_000_000L, false, "", ""));
        apply(new Intent.RunText(P1, "off", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 900_000L, 1_000_000L, false, "", "no threshold"));
        assertThat(effects).as("a test's reducer, no threshold: never")
                .containsExactly(new Effect.DesktopNotify("work", "Turn finished"));
    }

    /// A compacted context estimate updates the meter even above the threshold, without starting a checkpoint.
    @Test
    void aCompactionEstimateDisplaysWithoutStartingACheckpoint() {
        reducer = new Reducer(clock, () -> 40);
        state = States.twoPanels();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SessionContext("work", 300_000L, 1_000_000L));
        apply(new Intent.RunText(P1, SessionSpec.COMPACT_COMMAND, Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0, 410_000L, 1_000_000L, false, "", "", true));

        assertThat(state.session("work").orElseThrow().contextTokens()).isEqualTo(410_000L);
        assertThat(sent("/reflect --auto")).isZero();
    }

    /// One prompt of the user's leads to one automatic checkpoint and one carry-on, with the numbers of the recorded
    /// Claude Code 2.1.296 compaction (`queued-compact-interrupt.jsonl`) in a 200,000-token window at the 10 % minimum:
    /// the compaction ends with Claude Code's own count, 3,812, and the next call reads 31,921. That count re-arms
    /// nothing, so neither the carry-on nor the user's next prompt, both still above, runs a checkpoint. A compaction
    /// that does end with a call's context below the threshold re-arms the session, and still its carry-on runs no
    /// checkpoint: the next one waits for someone's prompt.
    @Test
    void oneUserPromptLeadsToOneAutomaticCheckpointAndOneCarryOn() {
        for (final boolean counted : List.of(true, false)) {
            final String when = counted ? "the compaction's own count" : "a call's context at the compaction";
            reducer = new Reducer(clock, () -> 10);
            state = States.twoPanels();
            apply(new Intent.StartSession("work"));
            apply(new Intent.SessionStarted("work"));
            apply(new Intent.RunText(P1, "a long task", Target.CLAUDE));
            apply(new Intent.SessionTurnEnded("work", 0, 0.1, 34_473L, 200_000L, false, "", "done"));
            int checkpoints = sent("/reflect --auto");
            int carryOns = 0;
            // the same cycle five times over, while each step follows the one before
            for (int cycle = 0; cycle < 5; cycle++) {
                apply(new Intent.SessionTurnEnded("work", 0, 0.1, 35_205L, 200_000L, false, "", "## Reflected"));
                if (sent(SessionSpec.COMPACT_COMMAND) == 0) {
                    break;
                }
                apply(new Intent.SessionTurnEnded("work", 0, 0.1, 3_812L, 200_000L, false, "", "", counted));
                carryOns += sent(Reducer.CONTINUE_PROMPT);
                apply(new Intent.SessionContext("work", 31_921L, 200_000L));
                apply(new Intent.SessionTurnEnded("work", 0, 0.1, 31_921L, 200_000L, false, "", "Nothing left to do."));
                checkpoints += sent("/reflect --auto");
            }
            assertThat(List.of(checkpoints, carryOns)).as(when + ": checkpoints and carry-ons").containsExactly(1, 1);

            apply(new Intent.RunText(P1, "the next step", Target.CLAUDE));
            apply(new Intent.SessionTurnEnded("work", 0, 0.1, 33_000L, 200_000L, false, "", "done too"));
            // the context a call read never fell below the threshold after the compaction's count: the same crossing;
            // after a call's context below it, the user's prompt is a crossing of its own
            assertThat(sent("/reflect --auto")).as(when + ": the user's next prompt, above").isEqualTo(counted ? 0 : 1);
        }
    }

    /// A task that goes on for one long turn after the carry-on crosses the threshold again: a model call of that turn
    /// read the context below it, so this is a crossing of its own, and the next checkpoint needs nobody's prompt. Each
    /// repeat takes a window's worth of real work; a compaction that cannot get below the threshold repeats nothing,
    /// as the test above holds.
    @Test
    void aCarryOnThatFillsTheContextAgainRunsTheNextCheckpoint() {
        reducer = new Reducer(clock, () -> 40);
        state = States.twoPanels();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "a long task", Target.CLAUDE));
        for (int crossing = 0; crossing < 3; crossing++) {
            apply(new Intent.SessionTurnEnded("work", 0, 0.1, 420_000L, 1_000_000L, false, "", "at it"));
            assertThat(sent("/reflect --auto")).as("crossing %d: the checkpoint", crossing).isEqualTo(1);
            apply(new Intent.SessionTurnEnded("work", 0, 0.1, 430_000L, 1_000_000L, false, "", "## Reflected"));
            apply(new Intent.SessionTurnEnded("work", 0, 0.1, 30_000L, 1_000_000L, false, "", "", true));
            assertThat(sent(Reducer.CONTINUE_PROMPT)).as("crossing %d: the carry-on", crossing).isEqualTo(1);
            apply(new Intent.SessionContext("work", 35_000L, 1_000_000L));
            apply(new Intent.SessionContext("work", 410_000L, 1_000_000L));
        }
    }

    /// A session awaits its checkpoint until one is sent, by hand or below another session's header, and again once a
    /// model call of later work reads the context below the threshold; the checkpoint's own low reading does not count,
    /// and a session with no checkpoint command never awaits one.
    @Test
    void aSessionAwaitsItsCheckpointUntilOneIsSent() {
        for (final String reflect : List.of("/reflect", "[from session foreman]\n/reflect")) {
            reducer = new Reducer(clock, () -> 40);
            state = States.twoPanels();
            apply(new Intent.StartSession("work"));
            apply(new Intent.SessionStarted("work"));
            assertThat(state.session("work").orElseThrow().awaitsCheckpoint()).as("fresh").isTrue();

            apply(new Intent.RunText(P1, reflect, Target.CLAUDE));
            apply(new Intent.SessionContext("work", 390_000L, 1_000_000L));
            apply(new Intent.SessionContext("work", 410_000L, 1_000_000L));
            assertThat(state.session("work").orElseThrow().awaitsCheckpoint()).as("during " + reflect).isFalse();
            apply(new Intent.PromptSession("work", "queued work", "foreman", Optional.empty()));
            apply(new Intent.SessionTurnEnded("work", 1, 0.1, 410_000L, 1_000_000L, false, "", "## Reflected"));
            assertThat(state.session("work").orElseThrow().awaitsCheckpoint()).as("after " + reflect).isFalse();
            apply(new Intent.SessionContext("work", 30_000L, 1_000_000L));
            assertThat(state.session("work").orElseThrow().awaitsCheckpoint()).as("below again").isTrue();
        }
        final SessionSpec silent = new SessionSpec("work", "/w", "", "", 0.0, "", StartMode.NEW, "", "");
        assertThat(state.session("work").orElseThrow().withSpec(silent).awaitsCheckpoint()).as("no command").isFalse();
    }

    /// A reflect sent while a turn runs follows that turn, so the turn awaits it; the reflect's own turn awaits none,
    /// though the turn before it ended below the threshold and armed the session.
    @Test
    void aTurnAwaitsTheReflectQueuedBehindItAndTheReflectAwaitsNone() {
        reducer = new Reducer(clock, () -> 40);
        state = States.twoPanels();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "a long task", Target.CLAUDE));
        apply(new Intent.RunText(P1, "/reflect", Target.CLAUDE));
        assertThat(state.session("work").orElseThrow().awaitsCheckpoint()).as("the running turn").isTrue();

        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 390_000L, 1_000_000L, false, "", "done"));
        assertThat(state.session("work").orElseThrow().checkpointArmed()).isTrue();
        assertThat(state.session("work").orElseThrow().awaitsCheckpoint()).as("the reflect's own turn").isFalse();
    }

    /// A prompt queued behind the turn that crosses the threshold runs first: the checkpoint waits for the queue to
    /// empty, then reflect, compaction and carry-on follow one another.
    @Test
    void theCheckpointWaitsForAQueuedPromptThenRunsInOrder() {
        reducer = new Reducer(clock, () -> 40);
        state = States.twoPanels();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "a long task", Target.CLAUDE));
        apply(new Intent.RunText(P1, "one more thing", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 420_000L, 1_000_000L, false, "", "done"));
        assertThat(sent("/reflect --auto")).as("a prompt still waits").isZero();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 425_000L, 1_000_000L, false, "", "done too"));
        assertThat(sent("/reflect --auto")).isEqualTo(1);
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 430_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(sent(SessionSpec.COMPACT_COMMAND)).isEqualTo(1);
        assertThat(sent(Reducer.CONTINUE_PROMPT)).isZero();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 30_000L, 1_000_000L, false, "", "", true));
        assertThat(sent(Reducer.CONTINUE_PROMPT)).isEqualTo(1);
    }

    /// A reflect typed below the threshold whose own calls cross it is that crossing's checkpoint: its end sends
    /// `/compact` alone, no `/reflect --auto` and, once the compaction ends, no carry-on (Miguel, 2026-11-20); one that
    /// ends below compacts nothing.
    @Test
    void aReflectByHandThatCrossesTheThresholdIsFollowedByItsCompactionOnly() {
        reducer = new Reducer(clock, () -> 40);
        state = States.twoPanels();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SessionContext("work", 300_000L, 1_000_000L));
        apply(new Intent.RunText(P1, "/reflect", Target.CLAUDE));
        apply(new Intent.SessionContext("work", 350_000L, 1_000_000L));
        apply(new Intent.SessionContext("work", 420_000L, 1_000_000L));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 430_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(List.of(sent("/reflect --auto"), sent(SessionSpec.COMPACT_COMMAND))).containsExactly(0, 1);
        assertThat(state.session("work").orElseThrow().isCheckpointing()).isTrue();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 30_000L, 1_000_000L, false, "", "", true));
        assertThat(List.of(sent(Reducer.CONTINUE_PROMPT), sent(SessionSpec.COMPACT_COMMAND), sent("/reflect --auto")))
                .containsExactly(0, 0, 0);
        assertThat(state.session("work").orElseThrow().isCheckpointing()).isFalse();

        apply(new Intent.SessionContext("work", 30_000L, 1_000_000L));
        apply(new Intent.RunText(P1, "/reflect", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 200_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(List.of(sent("/reflect --auto"), sent(SessionSpec.COMPACT_COMMAND))).containsExactly(0, 0);
    }

    /// A Compact asked for while a reflect runs is held and sent once the reflect's turn ends, below the threshold
    /// too; its compaction's end sends nothing more; a reflect that fails drops it (Miguel, 2026-11-20).
    @Test
    void aCompactionAskedForDuringAReflectRunsOnceTheReflectEnds() {
        reducer = new Reducer(clock, () -> 40);
        state = States.twoPanels();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "/reflect", Target.CLAUDE));
        apply(new Intent.SessionCommand("work", SessionSpec.COMPACT_COMMAND, ""));
        assertThat(sent(SessionSpec.COMPACT_COMMAND)).isZero();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 200_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(sent(SessionSpec.COMPACT_COMMAND)).isEqualTo(1);
        apply(new Intent.SessionCommand("work", SessionSpec.COMPACT_COMMAND, ""));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 30_000L, 1_000_000L, false, "", "", true));
        assertThat(List.of(sent(SessionSpec.COMPACT_COMMAND), sent(Reducer.CONTINUE_PROMPT))).containsExactly(0, 0);
        assertThat(state.session("work").orElseThrow().isCheckpointing()).isFalse();

        apply(new Intent.RunText(P1, "/reflect", Target.CLAUDE));
        apply(new Intent.SessionCommand("work", SessionSpec.COMPACT_COMMAND, ""));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 200_000L, 1_000_000L, true, "boom", ""));
        assertThat(sent(SessionSpec.COMPACT_COMMAND)).isZero();
        assertThat(state.session("work").orElseThrow().checkpointCompacts()).isFalse();
    }

    /// A Compact asked for during the automatic checkpoint's own compaction ends with it: one `/compact`, then the
    /// carry-on as always (Miguel, 2026-11-20).
    @Test
    void aCompactionAskedForDuringTheAutomaticCompactionEndsWithIt() {
        reducer = new Reducer(clock, () -> 40);
        state = States.twoPanels();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "a long task", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 420_000L, 1_000_000L, false, "", "at it"));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 430_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(sent(SessionSpec.COMPACT_COMMAND)).isEqualTo(1);
        apply(new Intent.SessionCommand("work", SessionSpec.COMPACT_COMMAND, ""));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 30_000L, 1_000_000L, false, "", "Compacted", true));
        assertThat(List.of(sent(SessionSpec.COMPACT_COMMAND), sent(Reducer.CONTINUE_PROMPT))).containsExactly(0, 1);
    }

    /// A reflect by hand that crosses the threshold with a prompt queued behind it is done: the queued prompt runs
    /// instead of the compaction, as after the automatic checkpoint, and no second checkpoint follows it.
    @Test
    void aReflectByHandWithWorkQueuedBehindItGivesWayToThatWork() {
        reducer = new Reducer(clock, () -> 40);
        state = States.twoPanels();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SessionContext("work", 300_000L, 1_000_000L));
        apply(new Intent.RunText(P1, "/reflect", Target.CLAUDE));
        apply(new Intent.PromptSession("work", "and then this", "foreman"));
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 430_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(List.of(sent("/reflect --auto"), sent(SessionSpec.COMPACT_COMMAND))).containsExactly(0, 0);
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 440_000L, 1_000_000L, false, "", "done"));
        assertThat(List.of(sent("/reflect --auto"), sent(SessionSpec.COMPACT_COMMAND))).containsExactly(0, 0);
    }

    /// A prompt that arrives while a held compaction waits drops it, and a warning says so (Miguel, 2026-11-20).
    @Test
    void aPromptThatArrivesBeforeTheCheckpointEndsDropsItsCompactionWithAWarning() {
        reducer = new Reducer(clock, () -> 40);
        state = States.twoPanels();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "/reflect", Target.CLAUDE));
        apply(new Intent.SessionCommand("work", SessionSpec.COMPACT_COMMAND, ""));
        apply(new Intent.PromptSession("work", "and then this", "foreman"));
        assertThat(state.notice().text())
                .isEqualTo("work: a prompt arrived before the checkpoint ended; the conversation is not compacted");
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 200_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(sent(SessionSpec.COMPACT_COMMAND)).isZero();
    }

    /// A reducer without a threshold arms nothing, whatever a model call read.
    @Test
    void aModelCallBelowNoThresholdArmsNothing() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        state = state.withSession(state.session("work").orElseThrow().withCheckpointArmed(false).withCarriedOn(true));
        apply(new Intent.SessionContext("work", 35_000L, 1_000_000L));
        final SessionState x = state.session("work").orElseThrow();
        assertThat(List.of(x.checkpointArmed(), x.carriedOn())).containsExactly(false, true);
    }

    /// At the threshold nothing runs for a session with no checkpoint command, for a turn that failed or was
    /// interrupted, or while background work is out; while a prompt is queued the queued prompt runs first and the
    /// check repeats at its end.
    @Test
    void theAutomaticCheckpointWaitsForTheSessionsOwnTurnToFinishAndNeedsACommand() {
        reducer = new Reducer(clock, () -> 40);
        final String title = state.panel(P1).orElseThrow().title();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));

        apply(new Intent.RunText(P1, "go", Target.CLAUDE));
        apply(new Intent.RunText(P1, "queued", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 500_000L, 1_000_000L, false, "", "first"));
        assertThat(effects).as("a prompt queued: it runs first")
                .doesNotHaveAnyElementsOfTypes(Effect.SendToClaude.class);
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 510_000L, 1_000_000L, false, "", "second"));
        assertThat(effects).as("at its end").containsExactly(new Effect.SendToClaude("work", "/reflect --auto", title));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 510_000L, 1_000_000L, true, "rate limited"));
        assertNoCompaction();
        apply(new Intent.RunText(P1, "/compact", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 20_000L, 1_000_000L, false, "", ""));
        assertThat(state.session("work").orElseThrow().checkpointArmed()).isTrue();

        apply(new Intent.RunText(P1, "fails", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 500_000L, 1_000_000L, true, "rate limited"));
        assertThat(effects).as("a failed turn").doesNotHaveAnyElementsOfTypes(Effect.SendToClaude.class);
        apply(new Intent.RunText(P1, "stopped", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 500_000L, 1_000_000L, true, "interrupted"));
        assertThat(effects).as("an interrupted turn").doesNotHaveAnyElementsOfTypes(Effect.SendToClaude.class);

        final BackgroundTask build = new BackgroundTask("b1", "local_bash", "build in the background", 0L);
        apply(new Intent.RunText(P1, "hand it off", Target.CLAUDE));
        apply(new Intent.SessionTasksChanged("work", List.of(build)));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 500_000L, 1_000_000L, false, "", "started a build"));
        assertThat(effects).as("background work out").doesNotHaveAnyElementsOfTypes(Effect.SendToClaude.class);
        apply(new Intent.SessionTasksChanged("work", List.of()));
        apply(new Intent.SessionTurnRunning("work"));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 505_000L, 1_000_000L, false, "", "the build passed"));
        assertThat(effects).as("the work back").containsExactly(new Effect.SendToClaude("work", "/reflect --auto",
                title));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 505_000L, 1_000_000L, true, "interrupted"));

        final SessionSpec silent = Specs.withCheckpoint(state.session("work").orElseThrow().spec(), "");
        state = state.withSession(state.session("work").orElseThrow().withSpec(silent).withCheckpointArmed(true));
        apply(new Intent.RunText(P1, "no command", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 600_000L, 1_000_000L, false, "", "big"));
        assertThat(effects).as("no checkpoint command: nothing")
                .containsExactly(new Effect.DesktopNotify("work", "Turn finished"));
    }

    /// A session is locked from its checkpoint command's send until the `/compact` that follows has ended, whether the
    /// button sent it or the threshold did; a checkpoint command typed in its panel locks it for its own turn, which
    /// no compaction follows. A checkpoint queued behind a prompt locks the session from its send.
    @Test
    void aSessionIsLockedFromItsCheckpointUntilTheCompactionThatFollowsEnds() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        assertThat(locked()).as("idle").isFalse();

        apply(new Intent.Checkpoint("work"));
        assertThat(locked()).as("the button's checkpoint").isTrue();
        final String title = state.panel(P1).orElseThrow().title();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(effects).contains(new Effect.SendToClaude("work", SessionSpec.COMPACT_COMMAND, title));
        assertThat(locked()).as("through the compaction").isTrue();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 2_000L, 1_000_000L, false, "", ""));
        assertThat(locked()).as("the compaction ended").isFalse();

        reducer = new Reducer(clock, () -> 40);
        apply(new Intent.RunText(P1, "a short task", Target.CLAUDE));
        assertThat(locked()).as("a prompt").isFalse();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 10_000L, 1_000_000L, false, "", "below: armed"));
        apply(new Intent.RunText(P1, "a long task", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 400_000L, 1_000_000L, false, "", "done"));
        assertThat(effects).contains(new Effect.SendToClaude("work", "/reflect --auto", title));
        assertThat(locked()).as("the automatic checkpoint").isTrue();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 410_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(locked()).as("its compaction").isTrue();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 30_000L, 1_000_000L, false, "", ""));
        assertThat(locked()).as("the carry-on prompt runs unlocked").isFalse();
        assertThat(effects).contains(new Effect.SendToClaude("work", Reducer.CONTINUE_PROMPT, title));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 35_000L, 1_000_000L, false, "", "carried on"));

        reducer = new Reducer(clock);
        apply(new Intent.RunText(P1, "/reflect now", Target.CLAUDE));
        assertThat(locked()).as("typed").isTrue();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, false, "", "## Reflected"));
        assertNoCompaction();
        assertThat(locked()).as("typed: its own turn only").isFalse();

        apply(new Intent.RunText(P1, "go", Target.CLAUDE));
        apply(new Intent.Checkpoint("work"));
        assertThat(locked()).as("queued behind a prompt: from its send").isTrue();
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 9_000L, 1_000_000L, false, "", "gone"));
        assertThat(locked()).as("the prompt's turn ended, the checkpoint's runs").isTrue();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, false, "", "## Reflected"));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 2_000L, 1_000_000L, false, "", ""));
        assertThat(locked()).isFalse();
    }

    /// An interrupt goes through to a locked session; the interrupted checkpoint lifts the lock and sends no
    /// `/compact`. A failed checkpoint, an interrupted compaction and a process that ends lift it the same way.
    @Test
    void anInterruptLiftsTheLockAndTheConversationIsKept() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));

        apply(new Intent.Checkpoint("work"));
        apply(new Intent.InterruptSession("work"));
        assertThat(effects).containsExactly(new Effect.InterruptClaude("work"));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, true, "interrupted"));
        assertNoCompaction();
        assertThat(locked()).as("interrupted").isFalse();
        apply(new Intent.RunText(P1, "carry on", Target.CLAUDE));
        assertThat(effects).as("the panel takes prompts again")
                .contains(new Effect.SendToClaude("work", "carry on", state.panel(P1).orElseThrow().title()));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, false, "", "carried on"));

        apply(new Intent.Checkpoint("work"));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, true, "rate limited"));
        assertThat(locked()).as("failed").isFalse();

        apply(new Intent.Checkpoint("work"));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(locked()).as("compacting").isTrue();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, true, "interrupted"));
        assertThat(locked()).as("the compaction interrupted").isFalse();

        apply(new Intent.Checkpoint("work"));
        apply(new Intent.StopSession("work"));
        assertThat(effects).as("a stop goes through").containsExactly(new Effect.StopClaude("work"));
        apply(new Intent.SessionExited("work", 0, ""));
        assertThat(locked()).as("the process ended").isFalse();
        assertThat(state.session("work").orElseThrow().checkpointTurns()).isZero();
    }

    /// While the checkpoint runs, everything the window would do to the session is refused without a notice: a prompt
    /// run from its panel, the checkpoint again, a command, a fresh start, its settings, model and effort, removing it
    /// or its own panel, clearing its Session tab. A prompt another session sends queues and lifts the lock when the
    /// checkpoint's turn ends, its conversation kept. Another session and a panel without one go on as before.
    @Test
    void aLockedSessionRefusesWhatActsOnItAndOtherSessionsGoOn() {
        apply(new Intent.SaveSession("", SessionSpec.fresh("other", "/o")));
        final PanelId other = state.homePanel("other").orElseThrow().id();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.Checkpoint("work"));
        assertThat(locked()).isTrue();
        final Notice before = state.notice();

        final SessionSpec spec = state.session("work").orElseThrow().spec();
        for (final Intent refused : List.of(new Intent.RunText(P1, "more", Target.CLAUDE),
                new Intent.RunText(P1, "SELECT 1", Target.SQL), new Intent.Checkpoint("work"),
                new Intent.SessionCommand("work", "/cost"), new Intent.StartFresh("work"),
                new Intent.SaveSession("work", spec.withModel("opus")), new Intent.SetSessionModel("work", "opus"),
                new Intent.SetSessionEffort("work", "high"), new Intent.RemoveSession("work"),
                new Intent.RemovePanel(P1), new Intent.ClearTranscript("work"))) {
            final AppState was = state;
            apply(refused);
            assertThat(state).as("%s", refused).isSameAs(was);
            assertThat(effects).as("%s", refused).isEmpty();
        }
        assertThat(state.notice()).as("no notice").isEqualTo(before);

        apply(new Intent.RunText(other, "hello", Target.CLAUDE));
        assertThat(effects).as("another session").anySatisfy(e -> assertThat(e)
                .isInstanceOf(Effect.SendToClaude.class));
        apply(new Intent.RunText(P2, "SELECT 1", Target.SQL));
        assertThat(effects).as("a panel without a session")
                .anySatisfy(e -> assertThat(e).isInstanceOf(Effect.ExecuteSql.class));
        assertThat(state.session("other").orElseThrow().isCheckpointing()).isFalse();

        apply(new Intent.PromptSession("work", "after it", "lead"));
        assertThat(effects).as("queued")
                .contains(new Effect.SendToClaude("work", "after it", state.panel(P1).orElseThrow().title(), "", true));
        assertThat(state.session("work").orElseThrow().pendingTurns()).isEqualTo(2);
        assertThat(locked()).as("until the checkpoint's turn ends").isTrue();
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 9_000L, 1_000_000L, false, "", "## Reflected"));
        assertNoCompaction();
        assertThat(locked()).as("the queued prompt runs unlocked").isFalse();
    }

    /// The lock holds for the locked session's own panel once closed too (record 130): removing it from the Panels tab
    /// changes nothing, so the session is not removed mid-checkpoint with it.
    @Test
    void aLockedSessionsOwnPanelOnceClosedIsNotRemovedEither() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.Checkpoint("work"));
        assertThat(locked()).isTrue();
        apply(new Intent.ClosePanel(P1));
        assertThat(state.closedPanel(P1)).as("closed, kept").isPresent();
        final AppState was = state;
        apply(new Intent.RemovePanel(P1));
        assertThat(state).isSameAs(was);
        assertThat(effects).isEmpty();
        assertThat(state.session("work")).isPresent();
    }

    /// Due and the automatic checkpoint fall at one crossing (D3), also in the conversation a fresh start or a `/clear`
    /// begins after a checkpoint that never compacted: its first crossing runs the automatic checkpoint, not "due"
    /// alone.
    @Test
    void afterAFreshStartDueAndTheAutomaticCheckpointFireTogether() {
        reducer = new Reducer(clock, () -> 40);
        final String title = state.panel(P1).orElseThrow().title();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "go", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 450_000L, 1_000_000L, false, ""));
        assertThat(effects).as("first crossing: automatic checkpoint")
                .contains(new Effect.SendToClaude("work", "/reflect --auto", title));
        // the user stops the session before the compaction and starts a new conversation
        apply(new Intent.StopSession("work"));
        apply(new Intent.SessionExited("work", 0, ""));
        apply(new Intent.StartFresh("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "read the whole repository", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 450_000L, 1_000_000L, false, ""));
        assertThat(effects).as("the new conversation's first crossing")
                .contains(new Effect.SendToClaude("work", "/reflect --auto", title));
    }

    /// Once the automatic checkpoint's compaction has ended normally, the session is prompted from its panel to carry
    /// on (Miguel, 2026-11-01): no "Turn finished" for the compaction, the session unlocked and re-armed below the
    /// threshold, and the carry-on turn an ordinary one, which notifies at its end and sends nothing more.
    @Test
    void anAutomaticCheckpointCarriesOnOnceItsCompactionHasEnded() {
        reducer = new Reducer(clock, () -> 40);
        final String title = state.panel(P1).orElseThrow().title();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        crossTheThreshold(title);
        assertThat(state.session("work").orElseThrow().checkpointContinues()).as("the automatic origin").isTrue();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 460_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(effects).containsExactly(new Effect.SendToClaude("work", SessionSpec.COMPACT_COMMAND, title));
        assertThat(state.session("work").orElseThrow().checkpointContinues()).as("survives to the compaction").isTrue();

        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 30_000L, 1_000_000L, false, "", ""));
        assertThat(effects).as("the compaction ended: carry on, from the panel").containsExactly(
                new Effect.SendToClaude("work", Reducer.CONTINUE_PROMPT, title));
        final SessionState x = state.session("work").orElseThrow();
        assertThat(List.of(x.pendingTurns(), x.isCheckpointing(), x.checkpointContinues(), x.checkpointArmed()))
                .as("one turn, unlocked, nothing left to carry on, re-armed").containsExactly(1, false, false, true);

        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 60_000L, 1_000_000L, false, "", "the next step, done"));
        assertThat(effects).as("an ordinary turn").containsExactly(new Effect.DesktopNotify("work", "Turn finished"));
    }

    /// No carry-on prompt after the button's checkpoint, nor when the automatic one ends any other way: a prompt queued
    /// during its turn or its compaction (that prompt runs instead), its turn failed, interrupted or blank, its
    /// compaction failed or interrupted, its process ended. Each way clears the automatic origin.
    @Test
    void noCarryOnAfterTheButtonsCheckpointOrAnAutomaticOneThatEndsOtherwise() {
        reducer = new Reducer(clock, () -> 40);
        final String title = state.panel(P1).orElseThrow().title();
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));

        apply(new Intent.Checkpoint("work"));
        assertThat(state.session("work").orElseThrow().checkpointContinues()).as("the button").isFalse();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 9_000L, 1_000_000L, false, "", "## Reflected"));
        assertThat(effects).contains(new Effect.SendToClaude("work", SessionSpec.COMPACT_COMMAND, title));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 2_000L, 1_000_000L, false, "", ""));
        assertNoCarryOn("the button's compaction ended");
        assertThat(effects).containsExactly(new Effect.DesktopNotify("work", "Turn finished"));

        crossTheThreshold(title);
        apply(new Intent.PromptSession("work", "one more thing", "lead"));
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 460_000L, 1_000_000L, false, "", "## Reflected"));
        assertNoCarryOn("a prompt queued during the checkpoint");
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 460_000L, 1_000_000L, false, "", "one more thing, done"));
        assertNoCarryOn("the queued prompt's end");

        crossTheThreshold(title);
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 460_000L, 1_000_000L, false, "", "## Reflected"));
        apply(new Intent.PromptSession("work", "after the compaction", "lead"));
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 20_000L, 1_000_000L, false, "", ""));
        assertNoCarryOn("a prompt queued during the compaction");
        assertThat(effects).doesNotHaveAnyElementsOfTypes(Effect.SendToClaude.class);
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 20_000L, 1_000_000L, false, "", "done"));
        assertNoCarryOn("the queued prompt's end");

        for (final String failure : List.of("rate limited", TurnRules.INTERRUPTED)) {
            crossTheThreshold(title);
            apply(new Intent.SessionTurnEnded("work", 0, 0.1, 460_000L, 1_000_000L, true, failure));
            assertNoCarryOn("the checkpoint's turn: " + failure);
        }
        crossTheThreshold(title);
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 460_000L, 1_000_000L, false, "", " "));
        assertNoCarryOn("a blank answer: no compaction");

        for (final String failure : List.of("rate limited", TurnRules.INTERRUPTED)) {
            crossTheThreshold(title);
            apply(new Intent.SessionTurnEnded("work", 0, 0.1, 460_000L, 1_000_000L, false, "", "## Reflected"));
            apply(new Intent.SessionTurnEnded("work", 0, 0.1, 460_000L, 1_000_000L, true, failure));
            assertNoCarryOn("the compaction: " + failure);
        }

        crossTheThreshold(title);
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 460_000L, 1_000_000L, false, "", "## Reflected"));
        apply(new Intent.SessionExited("work", 1, "killed"));
        assertNoCarryOn("the process ended during the compaction");
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        crossTheThreshold(title);
        apply(new Intent.SessionExited("work", 1, "killed"));
        assertNoCarryOn("the process ended during the checkpoint");
    }

    /// Ordering sessions puts the named ones first in the given order and the rest after them in their place, saving
    /// once; the same order again saves nothing.
    @Test
    void sessionsAreOrderedAsToldTheRestKeepingTheirPlaceAfterThem() {
        apply(new Intent.SaveSession("", SessionSpec.fresh("alpha", "/a")));
        apply(new Intent.SaveSession("", SessionSpec.fresh("beta", "/b")));
        assertThat(state.sessions()).extracting(SessionState::name).containsExactly("work", "alpha", "beta");

        apply(new Intent.OrderSessions(List.of("beta", "nobody", "work")));
        assertThat(state.sessions()).extracting(SessionState::name).containsExactly("beta", "work", "alpha");
        assertThat(effects).singleElement().isInstanceOfSatisfying(Effect.SaveSessions.class,
                e -> assertThat(e.specs()).extracting(SessionSpec::name).containsExactly("beta", "work", "alpha"));

        apply(new Intent.OrderSessions(List.of("beta", "work", "alpha")));
        assertThat(effects).as("the same order saves nothing").isEmpty();
    }

    /// A stopped session stays due its checkpoint, and a fresh start resets its reflection to fresh.
    @Test
    void aFreshStartLeavesNothingDue() {
        reducer = new Reducer(clock, () -> 40);
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "go", Target.CLAUDE));
        apply(new Intent.RunText(P1, "queued", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 1, 0.1, 700_000L, 1_000_000L, false, ""));
        apply(new Intent.StopSession("work"));
        apply(new Intent.SessionExited("work", 0, ""));
        assertThat(state.session("work").orElseThrow().reflection().due()).as("a stopped session stays due").isTrue();
        apply(new Intent.StartFresh("work"));
        assertThat(state.session("work").orElseThrow().reflection()).isEqualTo(Reflection.FRESH);
    }

    /// A session's start time is zero until it is reported, kept when reported again for the same process and while
    /// stopping, and zero again once closed.
    @Test
    void aRunningSessionKnowsWhenItStarted() {
        clock.advance(10_000);
        apply(new Intent.StartSession("work"));
        assertThat(state.session("work").orElseThrow().startedMillis()).as("not yet").isZero();
        apply(new Intent.SessionStarted("work"));
        final long startedMillis = clock.millis();
        assertThat(state.session("work").orElseThrow().startedMillis()).isEqualTo(startedMillis);
        clock.advance(5_000);
        apply(new Intent.SessionStarted("work"));
        assertThat(state.session("work").orElseThrow().startedMillis()).as("reported again for the same process")
                .isEqualTo(startedMillis);
        apply(new Intent.StopSession("work"));
        assertThat(state.session("work").orElseThrow().startedMillis()).as("still stopping").isEqualTo(startedMillis);
        apply(new Intent.SessionExited("work", 0, ""));
        assertThat(state.session("work").orElseThrow().startedMillis()).isZero();
    }

    /// Clearing a working session's transcript is refused with a notice; between turns it emits ClearTranscript, once.
    @Test
    void theSessionTabIsClearedOnlyBetweenTurns() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "go", Target.CLAUDE));
        apply(new Intent.ClearTranscript("work"));
        assertThat(effects).isEmpty();
        assertThat(state.notice().text()).isEqualTo("Session work is working; clear it once the turn has ended");

        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 1_000L, 200_000L, false, ""));
        apply(new Intent.ClearTranscript("work"));
        assertThat(effects).containsExactly(new Effect.ClearTranscript("work"));
        apply(new Intent.ClearTranscript("nobody"));
        assertThat(effects).isEmpty();
    }

    /// A failed turn's error stays on the session until a new turn starts; the user's interrupt is not a failure.
    @Test
    void aFailedTurnIsRememberedOnTheSessionUntilTheNextOneStarts() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.RunText(P1, "go", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 1_000L, 200_000L, true, "rate limited"));
        assertThat(state.session("work").orElseThrow().lastTurnError()).isEqualTo("rate limited");

        apply(new Intent.RunText(P1, "again", Target.CLAUDE));
        assertThat(state.session("work").orElseThrow().lastTurnError()).as("a new turn supersedes the failure")
                .isEmpty();
        apply(new Intent.SessionTurnEnded("work", 0, 0.2, 1_000L, 200_000L, true, "interrupted"));
        assertThat(state.session("work").orElseThrow().lastTurnError()).as("the user's interrupt is not a failure")
                .isEmpty();
        apply(new Intent.RunText(P1, "once more", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.3, 1_000L, 200_000L, false, ""));
        assertThat(state.session("work").orElseThrow().lastTurnError()).isEmpty();
    }

    /// Stopping a session emits StopClaude, and its exit then marks it closed.
    @Test
    void stoppedSessionClosesCleanly() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.StopSession("work"));
        assertThat(effects).containsExactly(new Effect.StopClaude("work"));
        apply(new Intent.SessionExited("work", 143, ""));
        assertThat(state.session("work").orElseThrow().status()).isEqualTo(Status.CLOSED);
    }

    /// Changing the model of a running session sends `/model <name>` as a prompt and records the new model.
    @Test
    void modelChangeOnARunningSessionSendsTheSlashCommand() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SetSessionModel("work", "sonnet"));
        assertThat(effects).first().isEqualTo(new Effect.SendToClaude("work", "/model sonnet", "settings"));
        assertThat(state.session("work").orElseThrow().spec().model()).isEqualTo("sonnet");
    }

    /// A model of the other engine is refused, with a notice and for the agent that asks, while the session runs and
    /// once it has a conversation, which the other engine cannot resume; a session with neither takes it.
    @Test
    void aConversationKeepsItsEngine() {
        final Intent toCodex = new Intent.SetSessionModel("work", "sol");
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        assertRefused(toCodex, "stop it");
        apply(new Intent.SessionInit("work",
                new SessionInfo("c-1", "claude-opus-5-5", "/tmp", "2.1.310", "default", List.of())));
        apply(new Intent.StopSession("work"));
        apply(new Intent.SessionExited("work", 143, ""));
        assertRefused(toCodex, "cannot run on Codex");

        final SessionSpec spec = state.session("work").orElseThrow().spec();
        assertRefused(new Intent.SaveSession("work", spec.withModel("sol")), "cannot run on Codex");
        apply(new Intent.SetSessionModel("work", "haiku"));
        assertThat(state.session("work").orElseThrow().spec().model()).as("its own engine's").isEqualTo("haiku");

        apply(new Intent.SaveSession("work", onConversation(spec.withModel("sol"), "c-1", StartMode.NEW)));
        final SessionState moved = state.session("work").orElseThrow();
        assertThat(moved.spec().model()).as("on a new conversation, as the settings send it: with the old id")
                .isEqualTo("sol");
        assertThat(moved.spec().claudeSessionId()).as("never offered again as its own").isEmpty();
        assertThat(moved.info()).as("nor what Claude Code reported").isEqualTo(SessionInfo.NONE);
        apply(new Intent.SetSessionModel("work", "opus"));
        assertThat(state.session("work").orElseThrow().spec().model()).as("no conversation yet").isEqualTo("opus");
    }

    /// A clone, a new session and an edit onto a stored conversation take a conversation only for the engine that made
    /// it: the holder's, else Claude Code's, whose stored ones are the only ones listed.
    @Test
    void aConversationIsCopiedOnlyByItsOwnEngine() {
        final SessionSpec claude = SessionSpec.fresh("claude", "/tmp").withModel("opus").resumable("c-1");
        final SessionSpec codex = SessionSpec.fresh("codex", "/tmp").withModel("sol").resumable("t-1");
        state = state.withSessions(List.of(SessionState.closed(claude), SessionState.closed(codex)));
        final SessionSpec clone = onConversation(claude.withName("clone"), "c-1", StartMode.FORK);
        assertRefused(new Intent.SaveSession("", clone.withModel("sol")), "cannot run on Codex");
        assertRefused(new Intent.SaveSession("", onConversation(clone, "t-1", StartMode.FORK)),
                "cannot run on Claude Code");
        assertRefused(new Intent.SaveSession("codex", onConversation(codex, "stored", StartMode.FORK)),
                "no session holds the conversation");

        apply(new Intent.SaveSession("", clone));
        apply(new Intent.SaveSession("", onConversation(codex.withName("copy"), "t-1", StartMode.FORK)));
        assertThat(state.sessions()).extracting(SessionState::name)
                .containsExactly("claude", "codex", "clone", "copy");
    }

    /// A clone on a new conversation has no conversation, so it may run on the other engine and says nothing about the
    /// original's, wherever it is listed.
    @Test
    void aCloneOnANewConversationLeavesTheOriginalAlone() {
        final SessionSpec claude = SessionSpec.fresh("claude", "/tmp").withModel("opus").resumable("c-1");
        state = state.withSessions(List.of(SessionState.closed(claude)));
        apply(new Intent.SaveSession("",
                onConversation(claude.withName("clone").withModel("sol"), "c-1", StartMode.NEW)));
        assertThat(state.session("clone").orElseThrow().spec().claudeSessionId()).isEmpty();
        assertThat(effects).as("no conversation to read").noneMatch(Effect.LoadHistory.class::isInstance);

        apply(new Intent.OrderSessions(List.of("clone", "claude")));
        apply(new Intent.SetSessionModel("claude", "haiku"));
        assertThat(state.session("claude").orElseThrow().spec().model()).isEqualTo("haiku");
    }

    /// A session whose process crashed on its conversation keeps its engine: only one whose engine never reported the
    /// conversation may have the wrong model.
    @Test
    void aCrashedSessionKeepsItsEngine() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.SessionInit("work",
                new SessionInfo("c-1", "claude-opus-5-5", "/tmp", "2.1.310", "default", List.of())));
        apply(new Intent.SessionExited("work", 137, "killed"));
        assertRefused(new Intent.SetSessionModel("work", "sol"), "cannot run on Codex");
    }

    /// A session saved with the other engine's model before that was refused fails to start, and can then be put back,
    /// its conversation kept, also when an unstarted copy of it with the same model is listed first.
    @Test
    void aSessionThatFailedToStartCanBePutBackOnItsEngine() {
        final SessionSpec wrong = SessionSpec.fresh("codex", "/tmp").withModel("opus").resumable("t-1");
        state = state.withSessions(List.of(
                SessionState.closed(onConversation(wrong.withName("copy"), "t-1", StartMode.FORK)),
                SessionState.closed(wrong)));
        apply(new Intent.StartSession("codex"));
        apply(new Intent.SessionExited("codex", 1, "no such conversation"));
        apply(new Intent.SetSessionModel("codex", "sol"));
        final SessionSpec back = state.session("codex").orElseThrow().spec();
        assertThat(back.model()).isEqualTo("sol");
        assertThat(back.claudeSessionId()).isEqualTo("t-1");
        assertThat(back.startMode()).isEqualTo(StartMode.RESUME);
    }

    /// A running session is not moved to the other engine by an edit that gives it a new conversation either: its
    /// process would write its own conversation back.
    @Test
    void aRunningSessionKeepsItsEngineThroughAnEdit() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        final SessionSpec spec = state.session("work").orElseThrow().spec();
        assertRefused(new Intent.SaveSession("work", spec.restarted().withModel("sol")), "stop it");
    }

    /// Importing conversations skips one whose name or conversation id is known, adds the rest, and loads their
    /// history.
    @Test
    void importSkipsKnownNamesAndConversationIds() {
        apply(new Intent.SaveSession("", SessionSpec.imported("old", "/tmp", "id-1")));
        apply(new Intent.ImportSessions(List.of(
                SessionSpec.imported("old", "/x", "id-9"),
                SessionSpec.imported("dup", "/x", "id-1"),
                SessionSpec.imported("fresh", "/x", "id-2"))));
        assertThat(state.sessions()).extracting(s -> s.name()).containsExactly("work", "old", "fresh");
        assertThat(effects).contains(new Effect.LoadHistory(SessionSpec.imported("fresh", "/x", "id-2")));
    }

    /// Renaming a running session is refused, keeping it under its name, with a notice to stop it before renaming.
    @Test
    void renamingARunningSessionIsRefused() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SaveSession("work", States.WORK.withName("renamed")));
        assertThat(state.session("work")).isPresent();
        assertThat(state.notice().text()).contains("before renaming");
    }

    // ---- connections

    /// Renaming a connection rebinds every panel that used it to the new name and saves the panels.
    @Test
    void renamingAConnectionRebindsPanels() {
        apply(new Intent.SaveConnection("local", States.LOCAL.withName("lab")));
        assertThat(state.panels()).allSatisfy(p -> assertThat(p.connection()).isEqualTo("lab"));
        assertThat(effects).hasAtLeastOneElementOfType(Effect.SavePanels.class);
    }

    /// Editing an open connection closes it first, leaving it closed.
    @Test
    void changingAnOpenConnectionClosesIt() {
        apply(new Intent.OpenConnection("local"));
        apply(new Intent.ConnectionOpened("local"));
        final ConnectionSpec moved = new ConnectionSpec("local", "lab-host", 8812, "qdb", "admin", "quest", false);
        apply(new Intent.SaveConnection("local", moved));
        assertThat(effects).first().isEqualTo(new Effect.CloseDb("local"));
        assertThat(state.connection("local").orElseThrow().status()).isEqualTo(Status.CLOSED);
    }

    /// A connection removed or renamed while a query logs in, which the state does not know yet, is closed once its
    /// opening is told: nothing else would close one the state no longer holds.
    @Test
    void aConnectionOpenedAfterItsRemovalOrRenameIsClosed() {
        final AppState before = state;
        for (final Intent edit : List.of(new Intent.RemoveConnection("local"),
                new Intent.SaveConnection("local", States.LOCAL.withName("lab")))) {
            state = before;
            apply(edit);
            assertThat(effects).as("not known as open").doesNotHaveAnyElementsOfTypes(Effect.CloseDb.class);
            final AppState edited = state;
            apply(new Intent.ConnectionOpened("local"));
            assertThat(effects).as(edit.toString()).containsExactly(new Effect.CloseDb("local"));
            assertThat(state).isEqualTo(edited);
        }
    }

    /// An opened connection loads its schema quietly; exploring loads it to show; exploring with no connection emits
    /// nothing and warns.
    @Test
    void anOpenedConnectionReadsItsSchemaAndExploringShowsIt() {
        apply(new Intent.OpenConnection("local"));
        apply(new Intent.ConnectionOpened("local"));
        assertThat(effects).containsExactly(new Effect.LoadSchema(States.LOCAL, false));
        apply(new Intent.ExploreSchema("local"));
        assertThat(effects).containsExactly(new Effect.LoadSchema(States.LOCAL, true));
        apply(new Intent.ExploreSchema("nope"));
        assertThat(effects).isEmpty();
        assertThat(state.notice().level()).isEqualTo(Notice.Level.WARN);
    }

    /// Adding a connection under a taken name is refused with an error notice, the list unchanged.
    @Test
    void duplicateConnectionNameIsRefused() {
        apply(new Intent.SaveConnection("", ConnectionSpec.questDbDefaults("local")));
        assertThat(state.connections()).hasSize(1);
        assertThat(state.notice().level()).isEqualTo(Notice.Level.ERROR);
    }

    /// A save of a connection that is gone (removed or renamed elsewhere since the form was filled) is refused when
    /// asked first, in the words of the notice the reducer posts, with the list unchanged; a taken name is refused the
    /// same way, and a new connection under a free name is not.
    @Test
    void aSaveOfAConnectionThatIsGoneIsRefusedWhenAskedFirst() {
        final Intent.SaveConnection gone = new Intent.SaveConnection("lab", ConnectionSpec.questDbDefaults("lab"));
        assertThat(Reducer.refusal(state, gone)).contains("No connection called lab");
        assertThat(Reducer.refusal(state, new Intent.SaveConnection("", ConnectionSpec.questDbDefaults("local"))))
                .contains("A connection called local exists");
        assertThat(Reducer.refusal(state, new Intent.SaveConnection("", ConnectionSpec.questDbDefaults("lab"))))
                .isEmpty();
        apply(gone);
        assertThat(state.connections()).extracting(ConnectionState::name).containsExactly("local");
        assertThat(state.notice().text()).isEqualTo("No connection called lab");
    }

    /// Closing a connection cancels its active runs before closing it, marking them cancelled.
    @Test
    void closingAConnectionCancelsItsActiveRuns() {
        apply(new Intent.RunText(P1, "SELECT 1", Target.AUTO));
        apply(new Intent.ConnectionOpened("local"));
        apply(new Intent.CloseConnection("local"));
        assertThat(effects).containsExactly(new Effect.CancelSql(1L), new Effect.CloseDb("local"));
        assertThat(run(P1).status()).isEqualTo(RunStatus.CANCELLED);
    }

    /// An unchanged save keeps a connection's schema; removing it, pointing it elsewhere, or renaming it forgets the
    /// schema under its name.
    @Test
    void aConnectionRemovedRenamedOrPointedElsewhereHasItsSchemaForgottenAndAnUnchangedSaveKeepsIt() {
        apply(new Intent.SaveConnection("local", States.LOCAL));
        assertThat(effects).doesNotHaveAnyElementsOfTypes(Effect.ForgetSchema.class);
        apply(new Intent.SaveConnection("local", new ConnectionSpec("local", "lab-host", 8812, "qdb", "admin", "quest",
                false)));
        assertThat(effects).contains(new Effect.ForgetSchema("local"));
        apply(new Intent.SaveConnection("local", state.connection("local").orElseThrow().spec().withName("lab")));
        assertThat(effects).contains(new Effect.ForgetSchema("local"));
        apply(new Intent.RemoveConnection("lab"));
        assertThat(effects).contains(new Effect.ForgetSchema("lab"));
    }

    /// Removing a connection leaves no connection and unbinds every panel that used it.
    @Test
    void removingAConnectionUnbindsPanels() {
        apply(new Intent.RemoveConnection("local"));
        assertThat(state.connections()).isEmpty();
        assertThat(state.panels()).allSatisfy(p -> assertThat(p.connection()).isEmpty());
    }

    // ---- panels

    /// A new panel is titled by its number, takes the focused panel's connection but no session, and takes the focus.
    @Test
    void newPanelTakesTheFocusedConnectionNoSessionAndFocus() {
        final PanelId p3 = new PanelId("p3");
        apply(new Intent.AddPanel(p3, ""));
        assertThat(state.focused()).isEqualTo(p3);
        assertThat(state.panel(p3).orElseThrow()).satisfies(p -> {
            assertThat(p.title()).isEqualTo("panel 3");
            assertThat(p.connection()).isEqualTo("local");
            assertThat(p.session()).as("a session has one panel").isEmpty();
        });
    }

    // ---- a session has one panel

    /// Renaming a stopped session's own panel renames the session and forgets the old name, and renaming the session
    /// renames its panel; a running session refuses with a notice, and a panel that is not a session's own keeps its
    /// title.
    @Test
    void renamingASessionsOwnPanelRenamesTheSessionAndTheOtherWayRoundOnlyWhileItIsStopped() {
        state = onePanelPerSession();
        apply(new Intent.RenamePanel(P1, "build"));
        assertThat(state.session("build")).as("the tab renames the session").isPresent();
        assertThat(state.session("work")).isEmpty();
        assertThat(state.panel(P1).orElseThrow()).isEqualTo(new PanelState(P1, "build", "local", "build"));
        assertThat(effects).contains(new Effect.ForgetSession("work"));

        apply(new Intent.SaveSession("build", state.session("build").orElseThrow().spec().withName("deploy")));
        assertThat(state.panel(P1).orElseThrow().title()).as("the session renames its panel").isEqualTo("deploy");

        apply(new Intent.StartSession("deploy"));
        apply(new Intent.SessionStarted("deploy"));
        apply(new Intent.RenamePanel(P1, "ship"));
        assertThat(state.panel(P1).orElseThrow().title()).isEqualTo("deploy");
        assertThat(state.notice().text()).isEqualTo("Stop session deploy before renaming it");

        apply(new Intent.RenamePanel(P2, "deploy"));
        assertThat(state.panel(P2).orElseThrow().title()).as("a session's name is its own panel's").isEqualTo("two");
    }

    /// Opening a session that has a panel focuses that panel, adds none, and emits nothing.
    @Test
    void openingASessionThatHasAPanelBringsThatPanelForward() {
        state = onePanelPerSession();
        apply(new Intent.OpenSession("work", P2, P3));
        assertThat(state.focused()).isEqualTo(P1);
        assertThat(state.panels()).extracting(PanelState::id).containsExactly(P1, P2);
        assertThat(effects).isEmpty();
    }

    /// Opening a session without a panel adds its own panel named after it with the focused connection, focuses it and
    /// saves the panels, never giving another panel to it; an unknown session says so and adds none.
    @Test
    void openingASessionWithoutAPanelOpensItsOwnNamedAfterItAndTakesNoOtherPanel() {
        state = onePanelPerSession();
        apply(new Intent.OpenSession("eden", P2, P3));
        assertThat(state.panel(P2).orElseThrow().session()).as("a panel is never given another session").isEmpty();
        assertThat(state.panel(P3).orElseThrow()).isEqualTo(new PanelState(P3, "eden", "local", "eden"));
        assertThat(state.homePanel("eden")).map(PanelState::id).contains(P3);
        assertThat(state.focused()).isEqualTo(P3);
        assertThat(effects).containsExactly(new Effect.SavePanels(state.panels(), state.closed()));

        apply(new Intent.OpenSession("gone", P1, new PanelId("p4")));
        assertThat(state.notice().text()).isEqualTo("No session called gone");
        assertThat(state.panels()).hasSize(3);
    }

    /// A moved panel takes its new index, the others keep their order, the focus stays and the order is saved; an index
    /// before the start or past the end clamps, a panel already in place or an unknown panel saves nothing.
    @Test
    void aMovedPanelTakesItsNewPlaceTheOthersKeepTheirOrderAndTheOrderIsSaved() {
        final PanelId p3 = new PanelId("p3");
        apply(new Intent.AddPanel(p3, "three"));
        apply(new Intent.FocusPanel(P2));
        assertThat(state.panels()).extracting(PanelState::id).containsExactly(P1, P2, p3);

        apply(new Intent.MovePanel(P1, 2));
        assertThat(state.panels()).extracting(PanelState::id).containsExactly(P2, p3, P1);
        assertThat(state.focused()).as("a move keeps the focus").isEqualTo(P2);
        assertThat(effects).containsExactly(new Effect.SavePanels(state.panels(), state.closed()));

        apply(new Intent.MovePanel(P1, -4));
        assertThat(state.panels()).as("an index before the start is the start").extracting(PanelState::id)
                .containsExactly(P1, P2, p3);
        apply(new Intent.MovePanel(P1, 99));
        assertThat(state.panels()).as("an index past the end is the end").extracting(PanelState::id)
                .containsExactly(P2, p3, P1);

        apply(new Intent.MovePanel(P1, 2));
        assertThat(effects).as("a panel already in place saves nothing").isEmpty();
        apply(new Intent.MovePanel(new PanelId("gone"), 0));
        assertThat(effects).as("an unknown panel moves nothing").isEmpty();
    }

    /// Renaming a panel to another panel's title is refused with a notice and nothing saved; a panel may keep its own
    /// title.
    @Test
    void aPanelIsNotRenamedToAnotherPanelsTitle() {
        final String taken = state.panel(P2).orElseThrow().title();
        apply(new Intent.RenamePanel(P1, taken));
        assertThat(state.panel(P1).orElseThrow().title()).isNotEqualTo(taken);
        assertThat(effects).doesNotHaveAnyElementsOfTypes(Effect.SavePanels.class);
        assertThat(state.notice().text()).isEqualTo("A panel called " + taken + " exists");
        apply(new Intent.RenamePanel(P2, " " + taken + " "));
        assertThat(state.panel(P2).orElseThrow().title()).as("its own title is not taken").isEqualTo(taken);
    }

    /// A session created under the name of a panel without a session makes that panel its own; a new session otherwise
    /// comes with its own focused panel; a panel named like an existing session in another case is numbered, and a
    /// document's title does not become a session.
    @Test
    void aSessionCreatedWithAPanelsNameMakesThatPanelItsOwnAndNoPanelTakesASessionsName() {
        state = onePanelPerSession();
        apply(new Intent.SaveSession("", SessionSpec.fresh("two", "/w/two")));
        assertThat(state.panels()).as("no new panel: two, without a session, is its own").hasSize(2);
        assertThat(state.panel(P2).orElseThrow().session()).isEqualTo("two");
        assertThat(state.focused()).isEqualTo(P2);

        apply(new Intent.SaveSession("", SessionSpec.fresh("fresh", "/w/f")));
        final PanelState own = state.homePanel("fresh").orElseThrow();
        assertThat(own.title()).as("a new session comes with its own panel").isEqualTo("fresh");
        assertThat(state.focused()).isEqualTo(own.id());

        apply(new Intent.AddPanel(P3, "eden"));
        assertThat(state.panel(P3).orElseThrow().title()).as("a session's name is its own panel's").isEqualTo("eden 2");
        apply(new Intent.RenamePanel(P3, "Eden"));
        assertThat(state.notice().text()).isEqualTo("A session called Eden exists; its panel is its own");

        final PanelId doc = new PanelId("doc");
        apply(new Intent.AddPanel(doc, "PLAN.md", true));
        apply(new Intent.SaveSession("", SessionSpec.fresh("plan.md", "/w")));
        assertThat(state.notice().text()).as("a document's title is not a session's panel")
                .isEqualTo("A panel called plan.md exists; a session's name is its own panel's title");
        assertThat(state.session("plan.md")).isEmpty();
    }

    /// Binding a panel of comando's own to a session opens the session's own panel instead; a session's own panel is
    /// never detached; documents attach after the own panel and detach, the session staying.
    @Test
    void bindingAPanelOfComandosOwnOpensTheSessionsOwnPanelAndDocumentsAttachAndDetach() {
        state = onePanelPerSession();
        apply(new Intent.BindSession(P2, "work"));
        assertThat(state.panels()).as("the session keeps its panel; two keeps none").extracting(PanelState::session)
                .containsExactly("work", "");
        assertThat(state.focused()).isEqualTo(P1);

        apply(new Intent.BindSession(P1, ""));
        assertThat(state.panel(P1).orElseThrow().session()).as("its own panel is never detached").isEqualTo("work");
        assertThat(state.notice().text())
                .isEqualTo("work is its session's own panel; removing the session removes both");

        final PanelId doc = new PanelId("doc");
        final PanelId spec = new PanelId("spec");
        apply(new Intent.AddPanel(doc, "PLAN.md", true));
        apply(new Intent.AddPanel(spec, "SPEC.md", true));
        apply(new Intent.BindSession(doc, "work"));
        apply(new Intent.BindSession(spec, "work"));
        assertThat(state.panelsBoundToSession("work")).as("its own panel first, then its documents")
                .extracting(PanelState::id)
                .containsExactly(P1, doc, spec);
        assertThat(state.homePanel("work")).map(PanelState::id).contains(P1);

        apply(new Intent.BindSession(doc, ""));
        assertThat(state.panel(doc).orElseThrow().session()).isEmpty();
        assertThat(state.session("work")).isPresent();
    }

    /// Closing a session's panel keeps it among the closed ones with its session; opening or binding the session
    /// reopens that same panel and focuses it, giving no other panel the session.
    @Test
    void aClosedPanelKeepsItsSessionAndOpeningTheSessionReopensIt() {
        state = onePanelPerSession();
        apply(new Intent.ClosePanel(P1));
        assertThat(state.panels()).extracting(PanelState::id).containsExactly(P2);
        assertThat(state.closed()).containsExactly(new PanelState(P1, "work", "local", "work"));
        assertThat(effects).containsExactly(new Effect.ForgetPanel(P1), new Effect.SavePanels(state.panels(),
                state.closed()));

        apply(new Intent.OpenSession("work", P2, P3));
        assertThat(state.panels()).as("its own panel, not a new one").extracting(PanelState::id)
                .containsExactly(P2, P1);
        assertThat(state.focused()).isEqualTo(P1);
        assertThat(state.closed()).isEmpty();

        apply(new Intent.ClosePanel(P1));
        apply(new Intent.BindSession(P2, "work"));
        assertThat(state.closed()).as("a session has one panel, open or closed: binding opens it again").isEmpty();
        assertThat(state.panel(P2).orElseThrow().session()).isEmpty();
        assertThat(state.focused()).isEqualTo(P1);
    }

    /// Removing the last open panel, a document, deletes it and leaves a new empty panel with the same connection,
    /// focused.
    @Test
    void removingTheLastOpenPanelLeavesAnEmptyOneInItsPlace() {
        final PanelId doc = new PanelId("doc");
        state = AppState.initial(List.of(new PanelState(doc, "PLAN", "local", "", true)),
                List.of(ConnectionState.closed(States.LOCAL)), List.of());
        apply(new Intent.RemovePanel(doc));
        assertThat(state.panels()).singleElement().satisfies(p -> {
            assertThat(p.id()).isNotEqualTo(doc);
            assertThat(p.connection()).isEqualTo("local");
            assertThat(p.document()).isFalse();
        });
        assertThat(state.focused()).isEqualTo(state.panels().getFirst().id());
        assertThat(effects).contains(new Effect.DeletePanel(doc));
    }

    /// The empty panel that replaces the last open one gets a new id, never the id of a panel kept among the closed.
    @Test
    void theEmptyPanelThatReplacesTheLastNeverTakesAClosedPanelsId() {
        // nextId starts at 1 every run, while closed panels from an earlier run keep their ids
        final PanelId open = new PanelId("o");
        state = AppState.initial(List.of(new PanelState(open, "open", "", "")), List.of(), List.of())
                .withClosed(List.of(new PanelState(new PanelId("p-1"), "kept", "", "")));
        apply(new Intent.RemovePanel(open));
        assertThat(state.panels()).singleElement().satisfies(p -> assertThat(p.id()).isNotEqualTo(new PanelId("p-1")));
        assertThat(state.closed()).extracting(PanelState::id).containsExactly(new PanelId("p-1"));
    }

    /// A new panel's default `panel N` title skips a title a closed panel keeps.
    @Test
    void aNewPanelsDefaultTitleIsNotAClosedPanelsTitle() {
        apply(new Intent.AddPanel(P3, ""));
        apply(new Intent.ClosePanel(P3));
        apply(new Intent.AddPanel(new PanelId("p4"), ""));
        assertThat(state.panel(new PanelId("p4")).orElseThrow().title()).isNotEqualTo("panel 3");
    }

    /// A closed document is not kept and its file stays; removing a session's own panel removes the session and the
    /// panel's file, saying so; removing a plain panel deletes its file and saves the rest.
    @Test
    void aDocumentClosesForGoodAndARemovedPanelLosesItsFile() {
        state = onePanelPerSession();
        final PanelId doc = new PanelId("doc");
        apply(new Intent.AddPanel(doc, "PLAN.md", true));
        apply(new Intent.ClosePanel(doc));
        assertThat(state.closed()).as("a document is not kept").isEmpty();
        assertThat(effects).doesNotHaveAnyElementsOfTypes(Effect.DeletePanel.class);

        apply(new Intent.ClosePanel(P1));
        apply(new Intent.RemovePanel(P1));
        assertThat(state.closed()).isEmpty();
        assertThat(state.session("work")).as("a session's own panel goes with it").isEmpty();
        assertThat(state.notice().text()).isEqualTo("Removed session work and its panel");
        assertThat(effects).contains(new Effect.DeletePanel(P1), new Effect.ForgetSession("work"));

        apply(new Intent.AddPanel(P3, "three"));
        apply(new Intent.RemovePanel(P2));
        assertThat(state.panels()).extracting(PanelState::id).containsExactly(P3);
        assertThat(effects).containsExactly(new Effect.DeletePanel(P2), new Effect.SavePanels(state.panels(),
                state.closed()));
    }

    /// Closing the focused panel cancels and releases its run, forgets the panel and moves the focus to the remaining
    /// one.
    @Test
    void closingAPanelCancelsItsRunAndMovesFocus() {
        apply(new Intent.FocusPanel(P2));
        apply(new Intent.RunText(P2, "SELECT 1", Target.AUTO));
        apply(new Intent.ClosePanel(P2));
        assertThat(state.focused()).isEqualTo(P1);
        assertThat(state.runs()).isEmpty();
        assertThat(effects).startsWith(new Effect.CancelSql(1L), new Effect.ReleaseResult(1L),
                new Effect.ForgetPanel(P2));
    }

    /// Closing the only panel is refused with a warning, one panel kept.
    @Test
    void theLastPanelStays() {
        apply(new Intent.ClosePanel(P2));
        apply(new Intent.ClosePanel(P1));
        assertThat(state.panels()).hasSize(1);
        assertThat(state.notice().level()).isEqualTo(Notice.Level.WARN);
    }

    // ---- approvals

    /// An answered approval leaves the pending list and is resolved with the answer once; answering it again emits
    /// nothing.
    @Test
    void answeredApprovalIsRemovedAndResolved() {
        final Approval a = new Approval(3L, "work", ApprovalKind.QUESTION, "AskUserQuestion", "{}", "colour?", 1L);
        apply(new Intent.ApprovalRequested(a));
        assertThat(state.pendingApprovals("work")).isEqualTo(1);
        final ApprovalDecision answer = new ApprovalDecision.Answer(Map.of("colour?", "Red"));
        apply(new Intent.ApprovalAnswered(3L, answer));
        assertThat(state.approvals()).isEmpty();
        assertThat(effects).containsExactly(new Effect.ResolveApproval(a, answer));

        apply(new Intent.ApprovalAnswered(3L, answer)); // a second answer to the same card does nothing
        assertThat(effects).isEmpty();
    }

    /// A turn that ends with an MCP question waiting clears the card and releases the caller.
    @Test
    void anEndedTurnWithdrawsItsMcpQuestion() {
        apply(new Intent.SessionTurnRunning("work"));
        final Approval question = new Approval(3L, "work", ApprovalKind.QUESTION, ApprovalKind.ASK_USER,
                "{}", "Which report?", 1L);
        apply(new Intent.ApprovalRequested(question));
        assertThat(state.approvals()).containsExactly(question);
        apply(new Intent.SessionTurnEnded("work", 0, 0.0, 0L, 0L, true, "interrupted"));
        assertThat(state.approvals()).isEmpty();
        assertThat(effects).contains(new Effect.ResolveApproval(question, new ApprovalDecision.Deny("the turn ended")));
    }

    /// An approval request brings the Approvals tab forward; another panel focused keeps its own tab; while a card
    /// still waits Approvals stays; answering the last brings the Session tab forward on the own panel of the session
    /// that asked.
    @Test
    void aRequestBringsTheApprovalsTabForwardAndAnsweringTheLastBringsTheSessionTabOnThePanelThatAsked() {
        // the user is on the Results tab; while the cards wait the user focuses p2, which has no session
        apply(new Intent.SelectLowerTab(LowerTab.RESULTS));
        apply(new Intent.ApprovalRequested(new Approval(3L, "work", ApprovalKind.TOOL, "Bash", "{}", "ls", 1L)));
        assertThat(state.lowerTab()).as("a session asks: its card in front").isEqualTo(LowerTab.APPROVALS);
        apply(new Intent.ApprovalRequested(new Approval(4L, "work", ApprovalKind.TOOL, "Bash", "{}", "pwd", 1L)));
        apply(new Intent.FocusPanel(P2));
        assertThat(state.lowerTab()).as("p2 has its own tab: Approvals does not follow").isEqualTo(LowerTab.SESSION);
        // ⌃2 on p2, to answer there
        apply(new Intent.SelectLowerTab(LowerTab.APPROVALS));

        apply(new Intent.ApprovalAnswered(3L, ApprovalDecision.allowOnce()));
        assertThat(state.lowerTab()).as("a card still waits").isEqualTo(LowerTab.APPROVALS);
        apply(new Intent.ApprovalAnswered(4L, new ApprovalDecision.Deny("no")));
        assertThat(state.lowerTab()).isEqualTo(LowerTab.SESSION);
        assertThat(state.focused()).as("the session's first panel").isEqualTo(P1);
    }

    /// The last card answered while the user is on another tab leaves that tab, and a withdrawn card does not switch
    /// tabs.
    @Test
    void theLastCardAnsweredOrWithdrawnElsewhereLeavesTheTabsAlone() {
        apply(new Intent.ApprovalRequested(new Approval(3L, "work", ApprovalKind.TOOL, "Bash", "{}", "ls", 1L)));
        // the user went to another tab while the card waited
        apply(new Intent.SelectLowerTab(LowerTab.TERMINAL));
        apply(new Intent.ApprovalAnswered(3L, ApprovalDecision.allowOnce()));
        assertThat(state.lowerTab()).as("the user was not on the Approvals tab").isEqualTo(LowerTab.TERMINAL);

        apply(new Intent.ApprovalRequested(new Approval(4L, "work", ApprovalKind.TOOL, "Bash", "{}", "ls", 1L)));
        apply(new Intent.ApprovalWithdrawn(4L, "the session ended"));
        assertThat(state.lowerTab()).as("withdrawn, not answered").isEqualTo(LowerTab.APPROVALS);
    }

    // ---- views

    /// A view with the same title from the same session replaces the earlier one in place, keeping the user's tab and
    /// raising its version; a pinned view is not replaced, so a second one is added.
    @Test
    void sameTitleFromSameSessionReplacesUnlessPinned() {
        final ViewSpec first = new ViewSpec.Markdown("# one");
        final ViewSpec second = new ViewSpec.Markdown("# two");
        apply(new Intent.ShowView("work", "notes", first, Placement.LOWER));
        final long id = state.views().getFirst().id();
        assertThat(state.lowerTab()).isEqualTo(LowerTab.view(id));

        apply(new Intent.SelectLowerTab(LowerTab.SESSION));
        apply(new Intent.ShowView("work", "notes", second, Placement.LOWER));
        assertThat(state.lowerTab()).as("an update in place keeps the user's tab").isEqualTo(LowerTab.SESSION);
        assertThat(state.views()).singleElement().satisfies(v -> {
            assertThat(v.spec()).isEqualTo(second);
            assertThat(v.version()).isEqualTo(2L);
        });

        apply(new Intent.PinView(id, true));
        apply(new Intent.ShowView("work", "notes", first, Placement.LOWER));
        assertThat(state.views()).hasSize(2);
    }

    /// A view the user asked for is brought forward again, while a refresh of it updates its content without moving the
    /// user.
    @Test
    void theUsersOwnViewShowsAgainButARefreshDoesNotMoveTheUser() {
        apply(new Intent.ShowView("", "plot · one", new ViewSpec.Markdown("a"), Placement.LOWER));
        final long id = state.views().getFirst().id();
        apply(new Intent.SelectLowerTab(LowerTab.SESSION));
        apply(new Intent.ShowView("", "plot · one", new ViewSpec.Markdown("b"), Placement.LOWER)); // ⌘J again
        assertThat(state.lowerTab()).isEqualTo(LowerTab.view(id));

        apply(new Intent.SelectLowerTab(LowerTab.SESSION));
        apply(new Intent.RefreshView("plot · one", new ViewSpec.Markdown("c"))); // a live plot's new data
        assertThat(state.lowerTab()).isEqualTo(LowerTab.SESSION);
        assertThat(state.views().getFirst().spec()).isEqualTo(new ViewSpec.Markdown("c"));
    }

    /// A refresh arriving after the user ran a newer statement in the panel emits nothing and keeps the newer run.
    @Test
    void aLateRefreshNeverReplacesTheUsersNewerStatement() {
        apply(new Intent.RunText(P1, "SELECT * FROM t", Target.SQL));
        final long first = run(P1).requestId();
        apply(new Intent.SqlCompleted(first, 1, -1, false, 1, 1, 2));
        apply(new Intent.RunText(P1, "SELECT 2", Target.SQL));
        apply(new Intent.RefreshSql(P1, "SELECT * FROM t"));
        assertThat(effects).isEmpty();
        assertThat(run(P1).sql()).isEqualTo("SELECT 2");
    }

    /// Closing the selected view brings the Session tab forward.
    @Test
    void closingTheSelectedViewSelectsTheFirstTabTheSession() {
        apply(new Intent.ShowView("work", "t", new ViewSpec.Markdown("x"), Placement.LOWER));
        apply(new Intent.CloseView(state.views().getFirst().id()));
        assertThat(state.views()).isEmpty();
        assertThat(state.lowerTab()).isEqualTo(LowerTab.SESSION);
    }

    // ---- editor

    /// A panel edit that names no panel appends to the focused panel.
    @Test
    void editWithoutPanelTargetsTheFocusedOne() {
        apply(new Intent.EditPanel(null, "SELECT 42", EditMode.APPEND));
        assertThat(effects).containsExactly(new Effect.EditPanelText(P1, "SELECT 42", EditMode.APPEND));
    }

    /// A Gradle run starts in the session's folder and shows a running console view in front, which a failed finish
    /// marks failed.
    @Test
    void gradleRunsInTheSessionDirectoryAndShowsAConsole() {
        apply(new Intent.RunGradle(null, " :db:test "));
        final String dir = state.session("work").orElseThrow().spec().workDir();
        assertThat(effects).containsExactly(new Effect.RunGradle(1L, dir, ":db:test"));
        assertThat(console("gradle :db:test").state()).isEqualTo(ViewSpec.RunState.RUNNING);
        assertThat(state.lowerTab().kind()).isEqualTo(LowerTab.Kind.VIEW);

        clock.advance(1);
        apply(new Intent.CommandFinished(1L, 1, 20_000L, false,
                new ViewSpec.TreeNode("tests", "1 failed", List.of()), Map.of("LaneTest.cancel", "expected 1")));
        final ViewSpec.Console done = console("gradle :db:test");
        assertThat(done.state()).isEqualTo(ViewSpec.RunState.FAILED);
        assertThat(done.failures()).containsKey("LaneTest.cancel");
        assertThat(effects).containsExactly(new Effect.DesktopNotify("gradle :db:test", "failed in 20 s"));
    }

    /// Running the same command again cancels and forgets the running one, and one console view, under a new run id for
    /// the same panel, stays in front.
    @Test
    void rerunningACommandStopsAndReplacesTheRunningOne() {
        apply(new Intent.RunGradle(P1, "build"));
        apply(new Intent.SelectLowerTab(LowerTab.SESSION));
        apply(new Intent.RunGradle(P1, "build"));
        assertThat(effects).contains(new Effect.CancelCommand(1L), new Effect.ForgetCommand(1L));
        assertThat(state.views()).hasSize(1);
        assertThat(console("gradle build").runId()).isNotEqualTo(1L);
        assertThat(console("gradle build").panel()).isEqualTo(P1.value());
        assertThat(state.lowerTab()).isEqualTo(LowerTab.view(state.views().getFirst().id()));
    }

    /// Closing a running console's view cancels its command and forgets its output, leaving no view.
    @Test
    void closingARunningConsoleStopsItAndFreesItsOutput() {
        apply(new Intent.RunGradle(P1, "build"));
        assertThat(effects).singleElement().isInstanceOf(Effect.RunGradle.class);
        final long view = state.views().getFirst().id();
        apply(new Intent.CloseView(view));
        assertThat(effects).containsExactly(new Effect.CancelCommand(1L), new Effect.ForgetCommand(1L));
        apply(new Intent.CommandFinished(1L, 143, 10L, true, ViewSpec.TreeNode.NONE, Map.of()));
        assertThat(state.views()).isEmpty();
    }

    /// Text sent for a panel closed since goes to the focused panel, starting that panel's session.
    @Test
    void textForAPanelClosedSinceGoesToTheFocusedPanel() {
        apply(new Intent.RunText(new PanelId("closed-since"), "these tests failed", Target.CLAUDE));
        assertThat(effects).contains(new Effect.StartClaude(state.session("work").orElseThrow().spec()));
    }

    /// A prompt that names no panel goes to the focused panel's session, starting it.
    @Test
    void promptWithoutPanelGoesToTheFocusedPanelsSession() {
        apply(new Intent.RunText(null, "explain this failure", Target.CLAUDE));
        assertThat(effects).contains(new Effect.StartClaude(state.session("work").orElseThrow().spec()));
    }

    /// A stopped session starts again only for the user or one of its creators (record 44), whichever intent reaches
    /// it: a run from its panel, a command or the checkpoint that another session sends is refused with a notice
    /// naming it, and nothing starts; the same from the session's creator, or from the user, starts it.
    @Test
    void aStoppedSessionStartsOnlyForTheUserOrItsCreatorRecord44() {
        state = state.withSessions(List.of(SessionState.closed(States.WORK.withCreatedBy("foreman")).withStopped()));
        apply(new Intent.RunText(P1, "keep going", Target.CLAUDE, "rogue"));
        assertThat(effects).as("a run from another session").noneMatch(e -> e instanceof Effect.StartClaude);
        assertThat(state.notice().text()).isEqualTo(
                "rogue did not create session work, which was stopped; only the user or its creator starts it "
                + "(record 44)");
        apply(new Intent.SessionCommand("work", "/compact", "rogue"));
        apply(new Intent.Checkpoint("work", "rogue"));
        assertThat(effects).as("a command, the checkpoint").noneMatch(e -> e instanceof Effect.StartClaude);
        assertThat(Reducer.refusal(state, new Intent.SessionCommand("work", "/compact", "rogue")))
                .as("asked first, as a tool does")
                .contains("rogue did not create session work, which was stopped; only the user or its creator "
                        + "starts it (record 44)");

        apply(new Intent.SessionCommand("work", "/compact", "foreman"));
        assertThat(effects).as("its creator").anyMatch(e -> e instanceof Effect.StartClaude);
        state = state.withSessions(List.of(SessionState.closed(States.WORK.withCreatedBy("foreman")).withStopped()));
        apply(new Intent.RunText(P1, "go on", Target.CLAUDE));
        assertThat(effects).as("the user").anyMatch(e -> e instanceof Effect.StartClaude);
    }

    /// A session closed because comando quit, or whose process ended on its own, was not stopped: a prompt from a
    /// session that did not create it starts it (record 44's breaker holds for a stop only); once someone stops it, the
    /// same prompt is refused until it is started again.
    @Test
    void aSessionNobodyStoppedStartsForAnySessionRecord44() {
        state = state.withSessions(List.of(SessionState.closed(States.WORK.withCreatedBy("foreman"))));
        final Intent.PromptSession other = new Intent.PromptSession("work", "keep going", "other");
        assertThat(Reducer.refusal(state, other)).as("closed at launch").isEmpty();
        apply(other);
        assertThat(effects).as("closed at launch").anyMatch(e -> e instanceof Effect.StartClaude);

        state = state.withSession(state.session("work").orElseThrow().withStatus(Status.OPEN, ""));
        apply(new Intent.StopSession("work"));
        apply(new Intent.SessionExited("work", 0, ""));
        assertThat(state.session("work").orElseThrow().status()).as("its process ended").isEqualTo(Status.CLOSED);
        assertThat(Reducer.refusal(state, other)).as("stopped, then exited").get(InstanceOfAssertFactories.STRING)
                .contains("which was stopped");
        state = state.withSession(state.session("work").orElseThrow().withStatus(Status.OPEN, ""));
        assertThat(state.session("work").orElseThrow().stopped()).as("a start lifts the breaker").isFalse();
    }

    /// A prompt another session sends (session_send) reaches a stopped session under record 44 too: from a session that
    /// did not create it, nothing starts, nothing is added to its panel and the notice names the sender, as the
    /// refusal asked first does; the same prompt from its creator, or from the user, starts it.
    @Test
    void aPromptFromAnotherSessionStartsAStoppedSessionOnlyForItsCreatorRecord44() {
        state = state.withSessions(List.of(SessionState.closed(States.WORK.withCreatedBy("foreman")).withStopped()));
        final String refused = "rogue did not create session work, which was stopped; only the user or its creator "
                + "starts it (record 44)";
        final Intent.PromptSession rogue = new Intent.PromptSession("work", "keep going", "rogue");
        assertThat(Reducer.refusal(state, rogue)).as("asked first, as a tool does").contains(refused);
        apply(rogue);
        assertThat(effects).as("a prompt from another session").isEmpty();
        assertThat(state.notice().text()).isEqualTo(refused);

        final Intent.PromptSession foreman = new Intent.PromptSession("work", "go on", "foreman");
        assertThat(Reducer.refusal(state, foreman)).as("its creator").isEmpty();
        apply(foreman);
        assertThat(effects).as("its creator").anyMatch(e -> e instanceof Effect.StartClaude)
                .anySatisfy(e -> assertThat(e).isInstanceOfSatisfying(Effect.SendToClaude.class,
                        c -> assertThat(c.delivered()).isTrue()));
        state = state.withSessions(List.of(SessionState.closed(States.WORK.withCreatedBy("foreman")).withStopped()));
        assertThat(Reducer.refusal(state, new Intent.PromptSession("work", "go on", ""))).as("the user").isEmpty();
        apply(new Intent.PromptSession("work", "go on", ""));
        assertThat(effects).as("the user").anyMatch(e -> e instanceof Effect.StartClaude);
    }

    /// The reducer's refusal, asked before sending, names what it would refuse: a checkpoint with no command, a session
    /// name another session's panel holds; text that goes to the database is never refused for a session.
    @Test
    void aRefusalIsNamedBeforeTheIntentIsSent() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        assertThat(Reducer.refusal(state, new Intent.Checkpoint("work"))).isEmpty();
        state = state.withSession(state.session("work").orElseThrow().withSpec(Specs.withCheckpoint(States.WORK, "")));
        assertThat(Reducer.refusal(state, new Intent.Checkpoint("work")))
                .contains("Session work has no command to send: its checkpoint command is empty");
        final String panel = state.panel(P1).orElseThrow().title();
        assertThat(Reducer.refusal(state, new Intent.SaveSession("", SessionSpec.fresh(panel, "/tmp"))))
                .get(InstanceOfAssertFactories.STRING)
                .startsWith("A panel called " + panel + " exists");
        state = state.withSessions(List.of(SessionState.closed(States.WORK.withCreatedBy("foreman")).withStopped()));
        assertThat(Reducer.refusal(state, new Intent.RunText(P1, "SELECT 1", Target.AUTO, "rogue"))).as("SQL")
                .isEmpty();
    }

    /// An agent's intent that its tool let through just before the session's checkpoint began is dropped as the
    /// window's is (record 130), and a notice names the agent, which was answered "sent"; the window's own gesture is
    /// dropped silently.
    @Test
    void anAgentsIntentRefusedUnderTheCheckpointLockIsTold() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.Checkpoint("work"));
        final Notice before = state.notice();
        apply(new Intent.SessionCommand("work", "/cost"));
        assertThat(state.notice()).as("the window's").isEqualTo(before);
        apply(new Intent.SessionCommand("work", "/cost", "foreman"));
        assertThat(effects).isEmpty();
        assertThat(state.notice().text()).isEqualTo("foreman: SessionCommand not applied: the session is running its "
                + "checkpoint (record 130)");
    }

    /// No checkpoint interrupts or follows a running one, whoever asks (Miguel, 2026-11-30): a prompt another session,
    /// a peer instance or the overseer sends whose text below its `[from …]` header is the checkpoint command, the
    /// command sent as a session command, and the checkpoint itself are dropped, not queued, with a warning naming the
    /// sender; the window's own gesture stays silent, as its controls are off (record 130). An ordinary prompt from
    /// another session still queues.
    @Test
    void aCheckpointAskedForWhileOneRunsIsDroppedAndTold() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.Checkpoint("work"));
        assertThat(state.session("work").orElseThrow().isCheckpointing()).isTrue();
        final int turns = state.session("work").orElseThrow().pendingTurns();
        final String refused = ": checkpoint not sent to work: its checkpoint is running, and no checkpoint interrupts "
                + "or follows another (record 130)";
        final List<Intent> asks = List.of(
                new Intent.PromptSession("work", "[from session foreman]\n/reflect", "foreman"),
                new Intent.PromptSession("work", "[from instance main · overseer · session lead]\n/reflect --no-ask",
                        "peer:main"),
                new Intent.PromptSession("work", "[from session foreman]\n  /reflect\n", "foreman"),
                new Intent.SessionCommand("work", "/reflect", "foreman"),
                new Intent.Checkpoint("work", "foreman"));
        for (final Intent ask : asks) {
            final String from = TurnRules.from(ask);
            assertThat(Reducer.refusal(state, ask)).as("asked first: %s", ask).contains(from + refused);
            apply(ask);
            assertThat(effects).as("nothing sent: %s", ask).isEmpty();
            assertThat(state.notice().text()).as("told: %s", ask).isEqualTo(from + refused);
            assertThat(state.session("work").orElseThrow().pendingTurns()).as("queued: %s", ask).isEqualTo(turns);
        }
        final Notice told = state.notice();
        apply(new Intent.Checkpoint("work"));
        assertThat(effects).as("the window's").isEmpty();
        assertThat(state.notice()).as("the window's").isEqualTo(told);

        final Intent.PromptSession ordinary = new Intent.PromptSession("work", "[from session foreman]\nwhy /reflect?",
                "foreman");
        assertThat(Reducer.refusal(state, ordinary)).as("an ordinary prompt").isEmpty();
        apply(ordinary);
        assertThat(effects).as("an ordinary prompt queues").anyMatch(e -> e instanceof Effect.SendToClaude);
    }

    /// A reflect relayed by another session while the session's own reflect runs takes nothing from it: the running
    /// reflect still ends with its `/compact`, as no prompt arrived to cancel it (Miguel, 2026-11-30).
    @Test
    void aRefusedCheckpointLeavesTheRunningOnesCompactionAlone() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.Checkpoint("work"));
        apply(new Intent.PromptSession("work", "[from session foreman]\n/reflect", "foreman"));
        assertThat(effects).as("the relayed reflect is not queued").isEmpty();
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 30_000L, 200_000L, false, "", "## Reflected"));
        assertThat(sent(SessionSpec.COMPACT_COMMAND)).isEqualTo(1);
    }

    /// A reflect another session relays to an idle session locks it as the user's own does, read below the sender's
    /// header: a second one asked for meanwhile is refused, and a peer's ordinary prompt still queues (Miguel,
    /// 2026-11-30).
    @Test
    void aRelayedReflectLocksTheSessionSoNoSecondOneFollows() {
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.PromptSession("work", "[from session foreman]\n/reflect", "foreman"));
        assertThat(effects).as("sent").anyMatch(e -> e instanceof Effect.SendToClaude);
        assertThat(state.session("work").orElseThrow().isCheckpointing()).as("locked").isTrue();
        final Intent.PromptSession second = new Intent.PromptSession("work", "[from session lead]\n/reflect", "lead");
        assertThat(Reducer.refusal(state, second)).as("a second reflect").isPresent();
        apply(second);
        assertThat(effects).as("a second reflect").isEmpty();
    }

    /// A connection pointed at another host, port, database or user loses its saved password unless the save gives it
    /// again (record 20): a notice says to enter it again; a change of name or flags keeps it.
    @Test
    void aConnectionPointedElsewhereLosesItsSavedPassword() {
        final ConnectionSpec prod = new ConnectionSpec("prod", "db.internal", 5432, "sales", "app", "s3cret", true,
                "verify-full");
        state = state.withConnections(List.of(ConnectionState.closed(prod)));
        apply(new Intent.SaveConnection("prod", new ConnectionSpec("prod", "elsewhere", 5432, "sales", "app", "s3cret",
                true, "verify-full")));
        assertThat(state.connection("prod").orElseThrow().spec().password()).isEmpty();
        assertThat(state.notice().text()).startsWith("prod now logs in to app@elsewhere:5432/sales: its saved password "
                + "was for app@db.internal:5432/sales");
        state = state.withConnections(List.of(ConnectionState.closed(prod)));
        apply(new Intent.SaveConnection("prod", new ConnectionSpec("prod", "elsewhere", 5432, "sales", "app", "new",
                true, "verify-full")));
        assertThat(state.connection("prod").orElseThrow().spec().password()).as("given again").isEqualTo("new");
        state = state.withConnections(List.of(ConnectionState.closed(prod)));
        apply(new Intent.SaveConnection("prod", prod.withName("prod2")));
        assertThat(state.connection("prod2").orElseThrow().spec().password()).as("renamed: the same target")
                .isEqualTo("s3cret");
    }

    /// `spec` reaching conversation `id` by `mode`, as the settings' picker sends it.
    private static SessionSpec onConversation(final SessionSpec spec, final String id, final StartMode mode) {
        return new SessionSpec(spec.name(), spec.workDir(), spec.model(), spec.effort(), spec.budgetUsd(), id, mode,
                spec.checkpoint(), spec.carried());
    }

    /** p1 "one" on work, p2 "two" with no session, a headless session eden. */
    private static AppState onePanelPerSession() {
        return AppState.initial(List.of(new PanelState(P1, "work", "local", "work"),
                new PanelState(P2, "two", "local", "")),
                List.of(ConnectionState.closed(States.LOCAL)),
                List.of(SessionState.closed(States.WORK), SessionState.closed(SessionSpec.fresh("eden", "/w/eden"))));
    }

    private void apply(final Intent intent) {
        final Transition t = reducer.apply(state, intent);
        state = t.state();
        effects = t.effects();
    }

    /// `intent` changes no session, and its notice and the answer an agent gets both hold `reason`.
    private void assertRefused(final Intent intent, final String reason) {
        final AppState before = state;
        assertThat(Reducer.refusal(state, intent)).hasValueSatisfying(r -> assertThat(r).contains(reason));
        apply(intent);
        assertThat(state.sessions()).isEqualTo(before.sessions());
        assertThat(effects).as("told to the user, nothing sent or saved")
                .allMatch(Effect.DesktopNotify.class::isInstance);
        assertThat(state.notice().level()).isEqualTo(Notice.Level.ERROR);
        assertThat(state.notice().text()).contains(reason);
    }

    private SqlRun run(final PanelId panel) {
        return state.runOf(panel).orElseThrow();
    }

    /// How many prompts reading `text` the last intent sent.
    private int sent(final String text) {
        return (int) effects.stream().filter(e -> e instanceof Effect.SendToClaude x && x.text().equals(text)).count();
    }

    /// Ends a turn of session `work` below the threshold of 40 % and another at 45 %, which runs the automatic
    /// checkpoint from the panel titled `title`.
    private void crossTheThreshold(final String title) {
        apply(new Intent.RunText(P1, "a short task", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 10_000L, 1_000_000L, false, "", "below"));
        apply(new Intent.RunText(P1, "a long task", Target.CLAUDE));
        apply(new Intent.SessionTurnEnded("work", 0, 0.1, 450_000L, 1_000_000L, false, "", "above"));
        assertThat(effects).containsExactly(new Effect.SendToClaude("work", "/reflect --auto", title));
    }

    /// No effect sends the carry-on prompt and the session no longer carries the automatic origin.
    private void assertNoCarryOn(final String when) {
        assertThat(effects).as(when).noneMatch(e -> e instanceof Effect.SendToClaude s && s.text()
                .equals(Reducer.CONTINUE_PROMPT));
        assertThat(state.session("work").orElseThrow().checkpointContinues()).as(when).isFalse();
    }

    /// Whether the session `work` is locked by its checkpoint.
    private boolean locked() {
        return state.session("work").orElseThrow().isCheckpointing();
    }

    /// No effect sends `/compact` or `/clear`: the conversation is kept.
    private void assertNoCompaction() {
        assertThat(effects).noneMatch(e -> e instanceof Effect.SendToClaude s
                && (s.text().equals(SessionSpec.COMPACT_COMMAND) || s.text().equals("/clear")));
    }

    // ---- development tools

    private ViewSpec.Console console(final String title) {
        return (ViewSpec.Console) state.views().stream().filter(v -> v.title().equals(title)).findFirst().orElseThrow()
                .spec();
    }
}
