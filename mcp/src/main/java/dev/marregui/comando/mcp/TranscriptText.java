package dev.marregui.comando.mcp;

import java.util.Locale;

import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;

/**
 * A session's transcript as text for another session, from a block index on: the prompts, the assistant's text, the
 * tool calls with their results, notes and turn ends. A block still streaming or running is shown as such, and the
 * cursor returned stops at the first of them, so the next read shows it again once it has finished.
 */
final class TranscriptText {

    /** The characters shown of one prompt or answer: set with the first version, no measurement recorded. */
    static final int MAX_TEXT = 4_000;
    /** The characters shown of a tool call's input: set as {@link #MAX_TEXT} was. */
    static final int MAX_TOOL_INPUT = 500;
    /** The characters shown of a tool's result, a note or a turn's end: set as {@link #MAX_TEXT} was. */
    static final int MAX_TOOL_RESULT = 2_000;

    private TranscriptText() {
    }

    /**
     * Blocks from {@code after} on, as at most {@code maxChars} characters of text (and at least one block);
     * {@code status} heads the text and {@code assistant} names who wrote the assistant's text ({@code Claude} or
     * {@code Codex}). An {@code after} beyond the end (a transcript that restarted) reads from the start.
     */
    static Read read(final String session, final String status, final String assistant, final Transcript t, int after,
            final int maxChars) {
        final int size = t.size();
        final StringBuilder body = new StringBuilder();
        String restarted = "";
        if (after > size) {
            restarted = "; the transcript restarted since that cursor, read from its start";
            after = 0;
        }
        int next = size;
        int unfinished = -1;
        for (int i = after; i < size; i++) {
            final Block b = t.get(i);
            if (b == null) {
                next = i; // cleared under the reader
                break;
            }
            final String entry = entry(i, b, assistant);
            if (body.length() + entry.length() > maxChars && body.length() > 0) {
                next = i;
                break;
            }
            body.append(entry);
            if (unfinished < 0 && !finished(b)) {
                unfinished = i;
            }
        }
        if (unfinished >= 0) {
            next = Math.min(next, unfinished);
        }
        final String head = "session " + session + " · " + status + " · " + size + " blocks, shown from " + after
                + " · next read: after " + next + restarted
                + (next < size && unfinished < 0 ? "; more blocks follow" : "") + '\n';
        return new Read(body.isEmpty() ? head + "(no blocks)\n" : head + body, next);
    }

    /**
     * The turn that answers the prompt at {@code prompt}, with Claude's text in it joined; tool calls and their
     * results, thinking and sub-agents' text are left out. A prompt sent while earlier turns still ran is answered
     * after their ends, so their text is not its answer. Without its own turn end (the session took queued prompts as
     * one turn), the text after the prompt up to the last turn end.
     */
    static Turn answer(final Transcript t, final int prompt) {
        int open = 0;
        for (int i = 0; i < prompt; i++) {
            final Block b = t.get(i);
            if (b instanceof Block.UserPrompt p && p.parent().isEmpty()) {
                open++;
            } else if (b instanceof Block.TurnEnd) {
                open = Math.max(0, open - 1);
            }
        }
        final int size = t.size();
        int start = prompt;
        int ends = 0;
        int lastEnd = -1;
        boolean lastError = false;
        // each block is read once: a clear() between two reads of one index would turn the second into null
        for (int i = prompt + 1; i < size; i++) {
            if (!(t.get(i) instanceof Block.TurnEnd end)) {
                continue;
            }
            if (ends == open) {
                return new Turn(true, end.error(), text(t, start, i));
            }
            ends++;
            start = i;
            lastEnd = i;
            lastError = end.error();
        }
        return lastEnd < 0 ? new Turn(false, false, text(t, prompt, size))
                : new Turn(true, lastError, text(t, prompt, lastEnd));
    }

    static boolean finished(final Block b) {
        return switch (b) {
            case Block.AssistantText a -> !a.streaming();
            case Block.Thinking th -> !th.streaming();
            case Block.ToolCall c -> c.status() != Block.ToolStatus.RUNNING;
            case Block.UserPrompt _, Block.Note _, Block.TurnEnd _ -> true;
        };
    }

    /** Claude's top-level text strictly between {@code from} and {@code to}. */
    private static String text(final Transcript t, final int from, final int to) {
        final StringBuilder out = new StringBuilder();
        for (int i = from + 1; i < to; i++) {
            if (t.get(i) instanceof Block.AssistantText a && a.parent().isEmpty() && !a.text().isBlank()) {
                if (!out.isEmpty()) {
                    out.append("\n\n");
                }
                out.append(a.text().strip());
            }
        }
        return out.toString();
    }

    private static String entry(final int i, final Block b, final String assistant) {
        final String sub = b.parent().isEmpty() ? "" : "(subagent) ";
        final String line = switch (b) {
            case Block.UserPrompt p -> "prompt" + (p.origin().isEmpty() ? "" : " from panel " + p.origin()) + ":\n"
                    + indent(clip(p.text(), MAX_TEXT));
            case Block.AssistantText a -> assistant + (a.streaming() ? " (still writing)" : "") + ":\n"
                    + indent(clip(a.text(), MAX_TEXT));
            case Block.Thinking th -> "thinking" + (th.tokens() > 0 ? " (" + th.tokens() + " tokens)" : "")
                    + (th.streaming() ? " (still thinking)" : "");
            case Block.ToolCall c -> "tool " + c.name() + " " + clip(c.inputJson(), MAX_TOOL_INPUT) + " → "
                    + c.status().name().toLowerCase(Locale.ROOT)
                    + (c.resultText().isEmpty() ? "" : ":\n" + indent(clip(c.resultText(), MAX_TOOL_RESULT)));
            case Block.Note n -> "note " + n.kind().name().toLowerCase(Locale.ROOT) + ": "
                    + clip(n.text(), MAX_TOOL_RESULT);
            case Block.TurnEnd e when !e.timed() -> "turn ended (stored conversation)";
            case Block.TurnEnd e -> String.format(Locale.ROOT, "turn %s: %d turns, %.1f s%s",
                    e.error() ? "failed" : "ended",
                    e.numTurns(), e.durationMillis() / 1000.0, e.text().isEmpty() || !e.error() ? ""
                    : ": " + clip(e.text(), MAX_TOOL_RESULT));
        };
        return "[" + i + "] " + sub + line + '\n';
    }

    private static String indent(final String text) {
        return "  " + text.strip().replace("\n", "\n  ");
    }

    private static String clip(final String s, final int max) {
        return McpTools.clip(s, max);
    }

    /** The text, and the index to pass as {@code after} next time. */
    record Read(String text, int next) {
    }

    /** A turn {@link #answer} found: whether it ended, whether it failed, and Claude's text in it. */
    record Turn(boolean ended, boolean failed, String text) {
    }
}
