package dev.marregui.comando.ui.panels.sessions;

import java.util.Optional;

import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Attention;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.RunStatus;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.ui.kit.format.Labels;

/**
 * What a panel's tab says about its work, so the user knows from the tab bar which panel to look at. One status per
 * tab, the first that applies: a session waiting for the user outranks everything, then an outcome not yet looked at,
 * then work in progress.
 */
public enum TabStatus {
    /** The panel's session waits for an answer: an approval, a question, a plan. Stays until answered. */
    NEEDS_YOU,
    /** The last turn failed, or the session died, while the user looked elsewhere. Clears when the tab is looked at. */
    ERROR,
    /** A turn or query finished while the user looked elsewhere. Clears when the tab is looked at. */
    DONE,
    /** A turn runs, or a query. */
    WORKING,
    /** No turn runs, but background work the session started has not ended: a sub-agent, a shell command. */
    WAITING,
    /** A session is bound and has nothing going on. */
    IDLE,
    /** No session; the panel is text and perhaps a connection. */
    NONE;

    /**
     * The status of {@code p}'s tab in {@code s} at {@code nowMillis}. A session's unread outcome is the session's own
     * ({@link Attention#unread}), the one answer the Sessions tab and the work list read; {@code unseen} says a query
     * of the panel ended while another tab was in front and the user has not looked since.
     */
    public static TabStatus of(final PanelState p, final AppState s, final boolean unseen, final long nowMillis) {
        final Optional<SessionState> session = p.session().isEmpty() ? Optional.empty() : s.session(p.session());
        final Optional<RunStatus> run = s.runOf(p.id()).map(SqlRun::status);
        final boolean unread = unseen || session.map(x -> Attention.unread(x, nowMillis)).orElse(false);
        if (session.isPresent() && s.pendingApprovals(session.get().name()) > 0) {
            return NEEDS_YOU;
        }
        if (unread && (session.map(TabStatus::failed).orElse(false)
                || run.map(r -> r == RunStatus.FAILED).orElse(false))) {
            return ERROR;
        }
        if (unread) {
            return DONE;
        }
        if (session.map(SessionState::isBusy).orElse(false) || run.map(RunStatus::isActive).orElse(false)) {
            return WORKING;
        }
        if (session.map(SessionState::isWaiting).orElse(false)) {
            return WAITING;
        }
        return session.isPresent() ? IDLE : NONE;
    }

    /** The tab's tooltip suffix, with the reason; empty for IDLE and NONE. */
    public static String describe(final PanelState p, final AppState s, final TabStatus status, final long nowMillis) {
        final Optional<SessionState> session = p.session().isEmpty() ? Optional.empty() : s.session(p.session());
        return switch (status) {
            case NEEDS_YOU -> {
                final int n = s.pendingApprovals(session.orElseThrow().name());
                yield " · needs you: " + n + (n == 1 ? " request" : " requests");
            }
            case ERROR -> " · failed"
                    + session.map(ss -> ss.status() == Status.FAILED ? ": " + ss.error() : ": " + ss.lastTurnError())
                    .filter(m -> m.length() > 2).orElse("");
            case DONE -> " · finished";
            case WORKING -> {
                final String what = session.filter(SessionState::isBusy).map(TabStatus::working)
                        .orElse("running");
                final long sinceMillis = session.map(SessionState::turnStartedMillis).orElse(0L);
                yield " · " + what + (sinceMillis > 0 ? " · turn " + Labels.elapsed(nowMillis - sinceMillis) : "");
            }
            case WAITING -> {
                final SessionState ss = session.orElseThrow();
                final long sinceMillis = ss.waitingSinceMillis();
                yield " · " + waiting(ss) + (sinceMillis > 0 ? " " + Labels.elapsed(nowMillis - sinceMillis) : "");
            }
            case IDLE, NONE -> "";
        };
    }

    /** Whether the user should look at the tab. */
    public boolean wantsAttention() {
        return this == NEEDS_YOU || this == ERROR;
    }

    /** What a session in a turn does, for every place that shows it: its tool's activity, else "working". */
    static String working(final SessionState ss) {
        return ss.activity().isEmpty() ? "working" : ss.activity();
    }

    /** What a waiting session waits on, for every place that shows it: "waiting on review agent". */
    static String waiting(final SessionState ss) {
        return "waiting on " + ss.waitingFor();
    }

    private static boolean failed(final SessionState ss) {
        return ss.status() == Status.FAILED || !ss.lastTurnError().isEmpty();
    }
}
