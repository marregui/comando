package dev.marregui.comando.ui.panels.sessions;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.BackgroundTask;
import dev.marregui.comando.core.state.Reflection;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.testkit.States;

import static org.assertj.core.api.Assertions.assertThat;

/// The words a session's row and bar show ([SessionRow], [SessionBar]).
/// - a running session row states its uptime and start time
/// - the checkpoint icon and tooltip change when a checkpoint is due
/// - a busy or waiting session says what it works or waits on and since when
class SessionTextsTest {

    /// A running session's details give its uptime in minutes, hours or days with the start time (and date past a day),
    /// "under a minute" below one minute, and no uptime once it is stopped.
    @Test
    void aRunningSessionRowSaysForHowLongAndItsDetailsWhenItStarted() {
        final ZoneId utc = ZoneOffset.UTC;
        final long startedMillis = Instant.parse("2026-10-16T09:12:30Z").toEpochMilli();
        final SessionState running = SessionState.closed(States.WORK).withStatus(Status.OPEN, "")
                .withStarted(startedMillis);
        assertThat(SessionRow.details(running, startedMillis + (3 * 60 + 5) * 60_000L, utc, ""))
                .contains("Uptime: 3 h 05 min, since 09:12\n");
        assertThat(SessionRow.details(running, startedMillis + 26 * 3_600_000L, utc, ""))
                .contains("Uptime: 1 d 2 h, since Oct 16 09:12\n");
        assertThat(SessionRow.details(running, startedMillis + 30_000, utc, ""))
                .contains("Uptime: under a minute, since 09:12\n");
        assertThat(SessionRow.details(running.withStatus(Status.CLOSED, ""), startedMillis + 60_000, utc, ""))
                .as("stopped")
                .doesNotContain("Uptime");
    }

    /// Reflect's menu icon is `checkpoint-due` only once the context has made it due; its tooltip names what it sends
    /// and says when it is due.
    @Test
    void theReflectIconIsPurpleOnlyWhenDue() {
        final SessionState x = SessionState.closed(States.WORK);
        assertThat(SessionBar.reflectIconName(x)).isEqualTo("checkpoint");
        assertThat(SessionBar.reflectTip(x)).isEqualTo("Reflect: sends /reflect");
        final SessionState due = x.withReflection(Reflection.FRESH.afterTurn(700_000L, 1_000_000L, 40));
        assertThat(SessionBar.reflectIconName(due)).isEqualTo("checkpoint-due");
        assertThat(SessionBar.reflectTip(due))
                .isEqualTo("Reflect, due: the context passed the checkpoint threshold; sends /reflect");
    }

    /// A session with two turns pending shows "working · turn …" ending with "1 queued"; an idle session shows nothing.
    @Test
    void aBusySessionShowsHowLongItWorksAndWhatIsQueued() {
        final SessionState x = SessionState.closed(States.WORK).withTurns(2, System.currentTimeMillis() - 5_000);
        assertThat(SessionBar.doingText(x)).contains("working · turn ").endsWith(" · 1 queued");
        assertThat(SessionBar.doingText(SessionState.closed(States.WORK))).isEmpty();
    }

    /// A session waiting on one background task names it with its elapsed seconds; on two it counts them; the chip
    /// keeps the session's name.
    @Test
    void aSessionWaitingOnBackgroundWorkSaysOnWhatAndSinceWhen() {
        final long startedMillis = System.currentTimeMillis() - 5_000;
        final BackgroundTask agent = new BackgroundTask("a1", "local_agent", "review agent", 0L);
        final SessionState one = SessionState.closed(States.WORK).withTasks(List.of(agent), startedMillis);
        assertThat(SessionBar.doingText(one)).startsWith("  waiting on review agent · ").endsWith(" s");
        final SessionState two = one.withTasks(List.of(agent, new BackgroundTask("b2", "local_bash",
                "build in the background", 0L)), startedMillis);
        assertThat(SessionBar.doingText(two)).startsWith("  waiting on 2 background tasks · ");
        assertThat(SessionBar.chipText(two)).as("the chip keeps still; what it does is told elsewhere")
                .isEqualTo("work");
    }
}
