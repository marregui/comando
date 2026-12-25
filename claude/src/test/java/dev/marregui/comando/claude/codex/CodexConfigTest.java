package dev.marregui.comando.claude.codex;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// [CodexConfig] reads what a Codex session's start depends on from the user's Codex configuration.
///
/// - Finds the MCP servers a `config.toml` declares, in every form TOML gives a key.
/// - Refuses a start under execpolicy rules that can run a command outside the sandbox.
class CodexConfigTest {

    @TempDir
    Path tmp;

    /// A table header names its server however it is spaced, quoted or followed by a comment.
    @Test
    void aHeaderNamesItsServer() {
        assertThat(names(
                "[mcp_servers.plain]",
                "command = \"plain\"",
                "[mcp_servers.commented] # the comment after the header",
                "[ mcp_servers . spaced ]",
                "[mcp_servers.\"a.b\"]",
                "[mcp_servers.'literal']",
                "[mcp_servers.plain.env]",
                "KEY = \"v\""))
                .containsExactly("plain", "commented", "spaced", "a.b", "literal");
    }

    /// The keys of the `[mcp_servers]` table, each given an inline table, are servers.
    @Test
    void theKeysOfTheServersTableAreServers() {
        assertThat(names(
                "[mcp_servers]",
                "x = { command = \"x\" }",
                "\"y.z\" = { command = \"y\", args = [\"a\", \"b\"] }",
                "w.command = \"w\""))
                .containsExactly("x", "y.z", "w");
    }

    /// Dotted keys name their server outside any table.
    @Test
    void aDottedKeyNamesItsServer() {
        assertThat(names(
                "model = \"gpt\"",
                "mcp_servers.x.command = \"x\"",
                "mcp_servers . \"a.b\" . args = [\"--flag\"]",
                "mcp_servers.inline = { command = \"i\" }"))
                .containsExactly("x", "a.b", "inline");
    }

    /// An inline table given to `mcp_servers` names each of its keys.
    @Test
    void anInlineServersTableNamesItsKeys() {
        assertThat(names(
                "mcp_servers = { x = { command = \"x\" }, \"a.b\" = { command = \"ab\" } }"))
                .containsExactly("x", "a.b");
    }

    /// A value spread over lines (a multi-line string, an array) is skipped whole: a line inside it that looks like a
    /// header or a key names nothing.
    @Test
    void aValueOverLinesNamesNothing() {
        assertThat(names(
                "notes = \"\"\"",
                "[mcp_servers.fake]",
                "\"\"\"",
                "list = [",
                "  \"[mcp_servers.also_fake]\",",
                "]",
                "[mcp_servers.real]"))
                .containsExactly("real");
    }

    /// A multi-line string inside an array is skipped with the array: the servers after it are still named.
    @Test
    void aMultiLineStringInAnArrayHidesNothingAfterIt() {
        assertThat(names(
                "[mcp_servers.first]",
                "args = [\"\"\"",
                "[mcp_servers.fake]",
                "]\"\"\", '''",
                "[mcp_servers.other]",
                "''']",
                "[mcp_servers.second]"))
                .containsExactly("first", "second");
    }

    /// An escaped quote, or up to two quotes before the closing three, do not end a multi-line string early.
    @Test
    void aMultiLineStringEndsAtItsOwnClosingQuotes() {
        assertThat(names(
                "note = \"\"\"a \\\"\"\" b",
                "[mcp_servers.fake]",
                "two quotes close it\"\"\"\"\"",
                "[mcp_servers.real]"))
                .containsExactly("real");
        assertThat(names(
                "args = [\"\"\"a\"\"\"\", '''",
                "[mcp_servers.fake]",
                "''']",
                "[mcp_servers.real]"))
                .as("one quote of its own, then the closing three")
                .containsExactly("real");
    }

    /// A byte order mark before the first line hides none of it.
    @Test
    void aByteOrderMarkHidesNothing() {
        assertThat(CodexConfig.serverNames((char) 0xFEFF + "mcp_servers.first.command = \"f\"\n[mcp_servers.second]"))
                .containsExactly("first", "second");
    }

    /// The Unicode escapes of a quoted key are read into its name, the four-digit and the eight-digit form.
    @Test
    void aQuotedKeyReadsItsUnicodeEscapes() {
        final String escape = "\\";
        assertThat(names(
                "mcp_servers.\"" + escape + "U0001F600x\".command = \"x\"",
                "[mcp_servers.\"caf" + escape + "u00e9\"]"))
                .containsExactly(new String(Character.toChars(0x1F600)) + "x", "caf" + (char) 0xE9);
    }

    /// Lines ending in CRLF name their servers as lines ending in LF do.
    @Test
    void crlfLinesNameTheirServers() {
        assertThat(CodexConfig.serverNames("[mcp_servers.a]\r\ncommand = \"a\"\r\n[mcp_servers]\r\nb = { }\r\n"))
                .containsExactly("a", "b");
    }

    /// A key of another table, or of a table this reader cannot read, names nothing.
    @Test
    void otherTablesNameNothing() {
        assertThat(names(
                "[profiles.mcp_servers]",
                "x = { command = \"x\" }",
                "[mcp_servers",
                "y = { command = \"y\" }"))
                .isEmpty();
    }

    /// The servers of every layer are named once, comando's left out.
    @Test
    void theServersOfEveryLayerAreNamedOnce() throws IOException {
        final Path config = Files.writeString(tmp.resolve("config.toml"), """
                [mcp_servers.comando]
                url = "http://127.0.0.1:1/mcp"
                [mcp_servers.user]
                command = "user"
                """);
        final Path work = Files.createDirectories(tmp.resolve("work"));
        Files.createDirectories(work.resolve(".codex"));
        Files.writeString(work.resolve(".codex").resolve("config.toml"), """
                mcp_servers.user.command = "user"
                mcp_servers.project = { command = "project" }
                """);
        assertThat(CodexConfig.mcpServers(config, work)).containsExactly("user", "project");
    }

    /// An execpolicy rule in the user's Codex home that allows a command refuses the start; with it gone the start
    /// may go on.
    @Test
    void anAllowRuleRefusesTheStart() throws IOException {
        final Path config = Files.writeString(tmp.resolve("config.toml"), "");
        final Path rules = Files.createDirectories(tmp.resolve("rules"));
        final Path work = Files.createDirectories(tmp.resolve("work"));
        Files.writeString(rules.resolve("default.rules"), "prefix_rule(pattern=['echo'], decision='allow')\n");
        assertThat(CodexConfig.unsafe(config, work)).contains("execpolicy");
        Files.writeString(rules.resolve("default.rules"), "");
        assertThat(CodexConfig.unsafe(config, work)).isEmpty();
    }

    /// A project rule whose decision is implicit, or given twice, refuses the start: neither shows the rule only
    /// restricts.
    @Test
    void aProjectRuleWithoutOneRestrictiveDecisionRefusesTheStart() throws IOException {
        final Path config = Files.writeString(tmp.resolve("config.toml"), "");
        final Path work = Files.createDirectories(tmp.resolve("work"));
        final Path project = Files.createDirectories(work.resolve(".codex").resolve("rules")).resolve("project.rules");
        Files.writeString(project, "prefix_rule(pattern=['echo', 'implicit'])\n");
        assertThat(CodexConfig.unsafe(config, work)).contains("project.rules");
        Files.writeString(project, "prefix_rule(pattern=['echo'], decision='prompt', decision='allow')\n");
        assertThat(CodexConfig.unsafe(config, work)).contains("project.rules");
        Files.writeString(project, "prefix_rule(pattern=['echo'], decision='forbidden')\n");
        assertThat(CodexConfig.unsafe(config, work)).isEmpty();
    }

    /// The advice names a way out that works: another Codex home for a rule in the configuration's own folder, and not
    /// for one in a `.codex/rules` above the working folder, the user's own included, which every home leaves in.
    @Test
    void theAdviceNamesAnotherCodexHomeOnlyWhereItHelps() throws IOException {
        final String allow = "prefix_rule(pattern=['echo'], decision='allow')\n";
        final Path isolated = Files.createDirectories(tmp.resolve("isolated"));
        final Path config = Files.writeString(isolated.resolve("config.toml"), "");
        final Path work = Files.createDirectories(tmp.resolve("home").resolve("project"));
        final Path own = Files.createDirectories(isolated.resolve("rules")).resolve("default.rules");
        Files.writeString(own, allow);
        assertThat(CodexConfig.unsafe(config, work)).contains(own.toString(), "use an isolated CODEX_HOME");
        Files.delete(own);

        final Path codexHome = Files.createDirectories(tmp.resolve("home").resolve(".codex"));
        final Path users = Files.createDirectories(codexHome.resolve("rules")).resolve("default.rules");
        Files.writeString(users, allow);
        assertThat(CodexConfig.unsafe(config, work))
                .contains(users.toString(), "another CODEX_HOME does not leave them out")
                .doesNotContain("isolated");
        final Path usersConfig = Files.writeString(codexHome.resolve("config.toml"), "");
        assertThat(CodexConfig.unsafe(usersConfig, work)).as("the configuration's own folder, above the project too")
                .contains("another CODEX_HOME does not leave them out").doesNotContain("isolated");
    }

    private static List<String> names(final String... lines) {
        return CodexConfig.serverNames(String.join("\n", lines));
    }
}
