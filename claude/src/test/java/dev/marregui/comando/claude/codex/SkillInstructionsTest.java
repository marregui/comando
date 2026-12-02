package dev.marregui.comando.claude.codex;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// Thread instructions advertise the kit's skill metadata and omit files without readable frontmatter.
class SkillInstructionsTest {

    @TempDir
    Path kit;

    /// Reads the name from frontmatter, folds a multiline description, and skips an unindexed skill.
    @Test
    void indexesSkillsWithReadableFrontmatter() throws IOException {
        final Path review = writeSkill("review", """
                ---
                name: 'deep-review' # invoke before reading
                description: >- # fold to a line
                  Invoke FIRST, before reading the diff.
                  Check the requirements # including defaults.
                allowed-tools: [Read]
                ---
                The procedure stays in the skill file.
                """);
        final Path reflect = writeSkill("reflect", """
                ---
                name: reflect # checkpoint
                description: "Capture the work
                  # before compaction." # timing
                ---
                """);
        writeSkill("draft", "name: draft\ndescription: An unindexed skill.\n");

        assertThat(CodexInstructions.forThread("Be a peer.", kit, "").lines().toList())
                .containsSubsequence(
                        "Read the whole SKILL.md of a skill whose description fits the task before acting, and follow"
                                + " it. Honour instructions to invoke a skill FIRST.",
                        "- reflect: Capture the work # before compaction. (" + reflect + ')',
                        "- deep-review: Invoke FIRST, before reading the diff. Check the requirements"
                                + " # including defaults. (" + review + ')')
                .noneMatch(line -> line.contains("draft") || line.contains("The procedure stays in the skill file."));
    }

    /// States each effort level and tells the model when and how to promote the active turn.
    @Test
    void explainsTurnAndReviewEffort() {
        assertThat(CodexInstructions.forThread("", kit, "raise-effort"))
                .contains("session's configured effort as your default (normally medium)",
                        "Only on an Edge task whose code, review or root-cause work merits high effort, "
                                + "invoke deep FIRST",
                        "raise your effort to high for the rest of the turn",
                        "Run this shell command immediately after reading deep: raise-effort",
                        "For every spawn_agent call, explicitly set reasoning_effort to medium",
                        "Use xhigh for a security or concurrency review lens on Edge code",
                        "Never use low, minimal or max.");
    }

    private Path writeSkill(final String directory, final String text) throws IOException {
        final Path folder = Files.createDirectories(kit.resolve("skills").resolve(directory));
        return Files.writeString(folder.resolve("SKILL.md"), text);
    }
}
