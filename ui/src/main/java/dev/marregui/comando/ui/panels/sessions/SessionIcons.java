package dev.marregui.comando.ui.panels.sessions;

import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.state.SessionState;

/**
 * A session's engine glyph and connection state, shared by its sidebar row, panel tab at rest and session bar.
 */
public final class SessionIcons {

    private SessionIcons() {
    }

    public static String of(final SessionState session) {
        final boolean codex = Engine.of(session.spec().model()) == Engine.CODEX;
        return switch (session.status()) {
            case OPEN -> codex ? "codex" : "claude";
            case OPENING, CLOSING -> codex ? "codex-starting" : "claude-starting";
            case FAILED -> codex ? "codex-failed" : "claude-failed";
            case CLOSED -> codex ? "codex-off" : "claude-off";
        };
    }
}
