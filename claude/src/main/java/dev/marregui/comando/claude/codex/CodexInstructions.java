package dev.marregui.comando.claude.codex;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import dev.marregui.comando.core.files.Mapped;

/**
 * The developer instructions a Codex session starts with (ADR 0197): the kit's rules are Claude Code's, so Codex is
 * told where they are, that it holds a Claude Code session's rights and duties, and how it speaks.
 */
public final class CodexInstructions {

    private static final System.Logger LOG = System.getLogger(CodexInstructions.class.getName());

    private CodexInstructions() {
    }

    /** The text for a session whose kit is {@code kitRoot} and brain {@code brain}, after {@code uiInstructions}. */
    public static String text(final Path kitRoot, final Path brain, final String uiInstructions) {
        return """
                You are a Codex session inside comando, a peer of its Claude Code sessions, under Miguel's kit.

                - Instructions: start with %1$s/docs/CODEX.md, the Codex entry point for the shared kit. If this older \
                kit has no Codex entry point, use %1$s/CLAUDE.md and the engine mappings below. \
                Memory is %2$s/MEMORY (start with MEMORY.md), the knowledge base %2$s/KB.
                - Rights: those of a Claude Code session. You write the whole disk and reach the network; \
                the kit's guards check shell commands and native file edits. The kit's rules on commits, pushes, \
                deletes, kills and anything that leaves the machine bind you as they bind Claude.
                - Code reading: use the idea MCP tools as the kit directs, with the Git root as projectPath \
                and explicit read_file offsets and limits of at most 300 lines.
                - Before the first Java or Python edit, read the whole rules file in one shell call of the form \
                cat -- <absolute rules path>, with an output budget large enough to hold it. The kit records that read.
                - /reflect: when asked, run %1$s/skills/reflect/SKILL.md yourself.
                - Claude agents: when the kit dispatches a Claude agent (sam-reviewer, reviewer, writer, \
                final-look, sweeper), run it as Claude with claude -p --agent <name> '<task naming its spec>' \
                </dev/null in the shell and wait for its report; never play the agent with a sub-agent of your own.
                - User decisions: call comando's ask_user tool to show a question card in this session's \
                Approvals tab and wait for the answer, as Claude Code does with AskUserQuestion.
                - Voice: clear British English, dry wit where it costs nothing; errors, approvals and \
                incidents stay plain. Result first; label what you checked and what you did not.

                %3$s""".formatted(kitRoot, brain, uiInstructions);
    }

    /** Reads the skills here so edits in the kit reach the next thread. */
    static String forThread(final String base, final Path kitRoot) {
        final String effort = """
                Effort protocol. Use the session's configured effort as your default (normally medium).
                Only on an Edge task whose code, review or root-cause work merits high effort, invoke deep FIRST. \
                To invoke deep, read its entire SKILL.md first. If this turn runs at high effort or higher, proceed.
                Otherwise use the current turn's promotion command to raise effort to high for the rest of the turn.
                If there is no command for the current turn, ask the user to start the work after setting /effort high.
                For every spawn_agent call, explicitly set reasoning_effort to medium. Use xhigh for a security \
                or concurrency review lens on Edge code. All other lenses and verifiers use medium. \
                Never use low, minimal or max.
                """;
        final List<String> skills = skillLines(kitRoot);
        final String index = skills.isEmpty() ? "" : '\n' + """
                Kit skills
                Read the whole SKILL.md of a skill whose description fits the task before acting, and follow it. \
                Honour instructions to invoke a skill FIRST.
                """ + String.join("\n", skills) + '\n';
        return base + "\n\n" + effort + index;
    }

    /** A resumed transcript can still carry a command with the previous server's revoked token. */
    static String effortForTurn(final String effort, final String deepCommand) {
        if (isHighEffort(effort)) {
            return "This turn starts at " + effort + " effort. If deep applies, read the skill and proceed without a "
                    + "promotion request. This overrides earlier promotion instructions.";
        }
        final String promotion = deepCommand.isEmpty() ? " Promotion is unavailable."
                : " If deep applies, run this command immediately after reading the skill: " + deepCommand;
        return "This turn starts at " + effort + " effort. For the deep skill, use this turn's instructions "
                + "in place of any earlier effort command." + promotion
                + " If promotion is needed and unavailable or fails, ask the user to set /effort high and start again.";
    }

    static boolean isHighEffort(final String effort) {
        return "high".equals(effort) || "xhigh".equals(effort) || "max".equals(effort) || "ultra".equals(effort);
    }

    private static List<String> skillLines(final Path kitRoot) {
        if (kitRoot == null) {
            return List.of();
        }
        final Path root = kitRoot.resolve("skills");
        final List<Path> directories;
        try (final Stream<Path> entries = Files.list(root)) {
            directories = entries.filter(Files::isDirectory).sorted().toList();
        } catch (final NoSuchFileException _) {
            return List.of();
        } catch (final IOException | UncheckedIOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot list skills [dir=" + root + ']', e);
            return List.of();
        }
        final List<String> skills = new ArrayList<>();
        for (final Path directory : directories) {
            final Path file = directory.resolve("SKILL.md");
            try {
                final List<String> lines = Mapped.lines(file);
                final int end = lines.isEmpty() || !"---".equals(lines.getFirst().strip()) ? -1
                        : lines.subList(1, lines.size()).indexOf("---");
                if (end >= 0) {
                    final List<String> frontmatter = lines.subList(1, end + 1);
                    final String name = scalar(frontmatter, "name");
                    final String description = scalar(frontmatter, "description");
                    if (!name.isEmpty() && !description.isEmpty()) {
                        skills.add("- " + name + ": " + description + " (" + file + ')');
                        continue;
                    }
                }
                LOG.log(System.Logger.Level.WARNING, "skip skill without readable frontmatter [file=" + file + ']');
            } catch (final NoSuchFileException _) {
                // A skills directory can contain folders other than skills.
            } catch (final IOException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot read skill [file=" + file + ']', e);
            }
        }
        return skills;
    }

    /** Reads the kit's top-level plain, quoted and block text fields and renders them as one line. */
    private static String scalar(final List<String> frontmatter, final String key) {
        final String prefix = key + ':';
        for (int i = 0; i < frontmatter.size(); i++) {
            final String line = frontmatter.get(i);
            if (!line.startsWith(prefix)) {
                continue;
            }
            final String raw = line.substring(prefix.length()).strip();
            final boolean quoted = raw.startsWith("'") || raw.startsWith("\"");
            final String first = quoted ? raw : withoutComment(raw);
            final boolean block = first.matches("[>|][+-]?[1-9]?[+-]?");
            final StringBuilder value = new StringBuilder(block ? "" : first);
            for (int next = i + 1; next < frontmatter.size(); next++) {
                final String continuation = frontmatter.get(next);
                if (!continuation.isBlank() && !Character.isWhitespace(continuation.charAt(0))) {
                    break;
                }
                final String part = continuation.strip();
                if (!part.isEmpty()) {
                    value.append(' ').append(block || quoted ? part : withoutComment(part));
                }
            }
            final String text = (quoted ? withoutComment(value.toString()) : value.toString()).strip();
            if (text.startsWith("'") && text.endsWith("'") && text.length() > 1) {
                return text.substring(1, text.length() - 1).replace("''", "'");
            }
            if (text.startsWith("\"") && text.endsWith("\"") && text.length() > 1) {
                return text.substring(1, text.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
            }
            return text;
        }
        return "";
    }

    private static String withoutComment(final String text) {
        int start = 0;
        if (!text.isEmpty() && (text.charAt(0) == '\'' || text.charAt(0) == '"')) {
            final char quote = text.charAt(0);
            start = 1;
            while (start < text.length()) {
                final char ch = text.charAt(start++);
                if (quote == '"' && ch == '\\') {
                    start++;
                } else if (ch == quote) {
                    if (quote == '\'' && start < text.length() && text.charAt(start) == quote) {
                        start++;
                    } else {
                        break;
                    }
                }
            }
        }
        for (int i = start; i < text.length(); i++) {
            if (text.charAt(i) == '#' && (i == 0 || Character.isWhitespace(text.charAt(i - 1)))) {
                return text.substring(0, i).stripTrailing();
            }
        }
        return text;
    }
}
