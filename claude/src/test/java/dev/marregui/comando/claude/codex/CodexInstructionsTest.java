package dev.marregui.comando.claude.codex;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The instructions a Codex session starts with.
class CodexInstructionsTest {

    /// A Claude agent the kit dispatches runs as Claude, headless, never as a Codex sub-agent playing it.
    @Test
    void claudeAgentsRunAsClaude() {
        final String text = CodexInstructions.text(Path.of("/kit"), Path.of("/kit/BRAIN"), "ui");

        assertThat(text).contains("reviewer, writer", "claude -p --agent <name>",
                "never play the agent with a sub-agent of your own");
    }
}
