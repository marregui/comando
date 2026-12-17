package dev.marregui.comando.ui.shell;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.SessionInfo;
import dev.marregui.comando.core.state.SessionState;

import static org.assertj.core.api.Assertions.assertThat;

/// [HelpActions] fills the About card's Claude Code row from Claude sessions only.
class HelpActionsTest {

    /// [HelpActions#claudeVersion] takes the most recently started Claude session's version; a Codex session started
    /// later is another program's version and is passed over; with no Claude session there is none.
    @Test
    void theAboutCardsClaudeCodeVersionComesFromAClaudeSession() {
        final SessionState claude = running(SessionSpec.fresh("eden", "/w"), "2.1.348", 1L);
        final SessionState codex = running(SessionSpec.fresh("sol", "/w").withModel("sol"), "0.178.0", 2L);
        assertThat(HelpActions.claudeVersion(List.of(claude, codex))).isEqualTo("2.1.348");
        assertThat(HelpActions.claudeVersion(List.of(codex))).isEmpty();
    }

    private static SessionState running(final SessionSpec spec, final String cliVersion, final long startedMillis) {
        return SessionState.closed(spec).withStatus(Status.OPEN, "").withStarted(startedMillis)
                .withInfo(new SessionInfo("id", spec.model(), "/w", cliVersion, "auto", List.of()), startedMillis);
    }
}
