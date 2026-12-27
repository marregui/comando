package dev.marregui.comando.core.state;

import java.util.List;
import java.util.Objects;

/**
 * The notice the status bar shows, and the recent ones.
 *
 * @param standing the notice the status bar shows: an error stands until the user dismisses it, a newer error replaces
 *                 it, or an event about the same subject clears it
 * @param history  the most recent notices, oldest first, at most {@link AppState#NOTICE_HISTORY}, including those that
 *                 did not reach the status bar because an error was standing
 */
public record Noticeboard(Notice standing, List<Notice> history) {

    /** No notice shown, and none before it. */
    public static final Noticeboard EMPTY = new Noticeboard(Notice.NONE, List.of());

    public Noticeboard {
        Objects.requireNonNull(standing, "notice");
        history = history == null ? List.of() : List.copyOf(history);
    }

    public Noticeboard withStanding(final Notice newStanding) {
        return new Noticeboard(newStanding, history);
    }
}
