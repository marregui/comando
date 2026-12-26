package dev.marregui.comando.mcp;

import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.RecordingSink;
import dev.marregui.comando.testkit.States;

import static org.assertj.core.api.Assertions.assertThat;

/// `terminal_read` answers for every `until` it accepts, also one whose match needs more stack than the thread has.
class TerminalReadUntilOverflowTest {

    /// A repeated alternative takes stack for every character it matches: over one line of a page's length the match
    /// ends in an answer, never in an `Error` out of the call.
    @Test
    void anUntilThatOverflowsTheStackIsAnswered(@TempDir final Path home) throws Exception {
        final McpTools tools = new McpTools(new RecordingSink(), States::twoPanels, new TranscriptRegistry(), null,
                AuditLog.none(), new FakeClock(), Duration.ofMinutes(1));
        tools.agentsFile(home.resolve("agents.json"));
        final TerminalToolsTest.FakeTerminals terminals = new TerminalToolsTest.FakeTerminals();
        terminals.pages = _ -> "xy".repeat(TerminalTools.MAX_PAGE_CHARS / 2 - 1) + "\n";
        tools.terminals(terminals);
        final McpTools.Outcome out = tools.call("foreman", "terminal_read",
                Json.readTree("{\"panel\":\"one\",\"until\":\"(x|y)*done\"}"));
        assertThat(out.text()).isNotEmpty();
    }
}
