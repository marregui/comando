package dev.marregui.comando.ui.widgets.transcript;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.json.Json;

import static org.assertj.core.api.Assertions.assertThat;

/// [ToolText] finds what a tool call's summary links to and what its card is titled by.
/// - a call links the file or web address it works on, never a script address
/// - a skill links its skill file when it exists under the root
class ToolTextTest {

    /// A Bash call is titled by its description, its first line when it has several; blank, by its command. Other
    /// tools' descriptions name no title.
    @Test
    void aBashCallIsTitledByItsDescription() {
        final String described = "{\"command\":\"ls\",\"description\":\"List\"}";
        assertThat(ToolText.title("Bash", Json.readTree(described))).isEqualTo("List");
        assertThat(ToolText.title("Bash", Json.readTree("{\"command\":\"ls\",\"description\":\" a\\nb\"}")))
                .isEqualTo("a …");
        assertThat(ToolText.title("Bash", Json.readTree("{\"command\":\"ls\",\"description\":\" \"}"))).isEqualTo("ls");
        assertThat(ToolText.title("Bash", Json.readTree("{\"command\":\"ls\"}"))).isEqualTo("ls");
        assertThat(ToolText.title("Read", Json.readTree("{\"file_path\":\"/a\",\"description\":\"x\"}")))
                .isEqualTo("/a");
        assertThat(ToolText.summary("Bash", Json.readTree(described))).isEqualTo("ls");
    }

    /// Read, Write and NotebookEdit link their path, trimmed; WebFetch links an `https` address but not a `javascript:`
    /// one; Bash links nothing.
    @Test
    void aCallsSummaryLinksTheFileOrAddressItWorksOn() throws Exception {
        assertThat(ToolText.target("Read", Json.readTree("{\"file_path\":\"/w/a.md\"}")))
                .isEqualTo("comando-file:/w/a.md");
        assertThat(ToolText.target("Write", Json.readTree("{\"file_path\":\" docs/b.md \"}")))
                .isEqualTo("comando-file:docs/b.md");
        assertThat(ToolText.target("NotebookEdit", Json.readTree("{\"notebook_path\":\"/w/n.ipynb\"}")))
                .isEqualTo("comando-file:/w/n.ipynb");
        assertThat(ToolText.target("WebFetch", Json.readTree("{\"url\":\"https://example.org/x\"}")))
                .isEqualTo("https://example.org/x");
        assertThat(ToolText.target("WebFetch", Json.readTree("{\"url\":\"javascript:alert(1)\"}")))
                .as("only web addresses").isEmpty();
        assertThat(ToolText.target("Bash", Json.readTree("{\"command\":\"ls\"}")))
                .as("a command's links are in its text").isEmpty();
    }

    /// [ToolText#skillFile] finds `<name>/SKILL.md`, also with a leading slash, and returns null for a missing skill, a
    /// plugin-qualified name and `..`.
    @Test
    void aSkillLinksItsSkillFileWhenItIsThere(@TempDir final Path root) throws Exception {
        Files.createDirectories(root.resolve("deep"));
        Files.writeString(root.resolve("deep/SKILL.md"), "---\nname: deep\n---\n");
        assertThat(ToolText.skillFile("deep", root)).isEqualTo(root.resolve("deep/SKILL.md"));
        assertThat(ToolText.skillFile("/deep", root)).as("as typed").isEqualTo(root.resolve("deep/SKILL.md"));
        assertThat(ToolText.skillFile("missing", root)).isNull();
        assertThat(ToolText.skillFile("plugin:deep", root)).as("a plugin's skill lives elsewhere").isNull();
        assertThat(ToolText.skillFile("..", root)).isNull();
    }
}
