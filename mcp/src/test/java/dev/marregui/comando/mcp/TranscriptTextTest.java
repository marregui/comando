package dev.marregui.comando.mcp;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;

import static org.assertj.core.api.Assertions.assertThat;

/// [TranscriptText] is what `session_read` answers and where it finds the answer to a prompt.
/// - The cursor stops at the first unfinished block, at the character limit, and never past the end.
/// - An answer is the text of the turn that belongs to the prompt, not of the turns queued before it.
class TranscriptTextTest {

    private static final int ROOMY = 100_000;

    private final Transcript transcript = new Transcript();

    /// Each kind of block has its own line, headed with its index, and a finished transcript's cursor is its size.
    @Test
    void everyKindOfBlockIsWritten() {
        add(new Block.UserPrompt("do it\nnow", "one", ""), text("on it", false),
                new Block.Thinking("m", 1, "", 12, false, ""),
                new Block.ToolCall("t1", "Bash", "{}", "a\nb", Block.ToolStatus.ERROR, "agent"),
                new Block.Note(Block.NoteKind.COMPACT, "compacted", ""), end(false, ""), end(true, "no quota"),
                new Block.TurnEnd(0, Block.TurnEnd.UNTIMED, 0, false, ""));
        final TranscriptText.Read read = read(0, ROOMY);
        assertThat(read.next()).isEqualTo(8);
        assertThat(read.text()).isEqualTo("""
                session work · idle · 8 blocks, shown from 0 · next read: after 8
                [0] prompt from panel one:
                  do it
                  now
                [1] Claude:
                  on it
                [2] thinking (12 tokens)
                [3] (subagent) tool Bash {} → error:
                  a
                  b
                [4] note compact: compacted
                [5] turn ended: 2 turns, 1.5 s
                [6] turn failed: 2 turns, 1.5 s: no quota
                [7] turn ended (stored conversation)
                """);
    }

    /// The cursor stays at the first block still being written, so the next read shows it again; the blocks after it
    /// are shown as well.
    @Test
    void theCursorStopsAtTheFirstUnfinishedBlock() {
        add(text("done", false), text("half", true), end(false, ""));
        final TranscriptText.Read read = read(0, ROOMY);
        assertThat(read.next()).isEqualTo(1);
        assertThat(read.text()).contains("[1] Claude (still writing):\n  half\n[2] turn ended")
                .doesNotContain("more blocks follow");
    }

    /// A read holds as many blocks as fit its limit and at least one, says that more follow, and its cursor leads to
    /// the rest.
    @Test
    void aReadIsLimitedToItsCharactersButHoldsAtLeastOneBlock() {
        add(text("first", false), text("second", false));
        final TranscriptText.Read first = read(0, 1);
        assertThat(first.next()).isEqualTo(1);
        assertThat(first.text()).contains("first", "; more blocks follow").doesNotContain("second");
        final TranscriptText.Read rest = read(first.next(), 1);
        assertThat(rest.next()).isEqualTo(2);
        assertThat(rest.text()).contains("second").doesNotContain("first", "more blocks follow");
    }

    /// A cursor past the end belongs to a transcript that was cleared: the read starts again and says so. A cursor at
    /// the end reads no block.
    @Test
    void aCursorPastTheEndReadsFromTheStart() {
        add(text("only", false));
        assertThat(read(5, ROOMY).text()).contains("shown from 0",
                "the transcript restarted since that cursor", "only");
        assertThat(read(1, ROOMY)).isEqualTo(new TranscriptText.Read(
                "session work · idle · 1 blocks, shown from 1 · next read: after 1\n(no blocks)\n", 1));
    }

    /// The answer to a prompt sent while another turn ran is the text after that turn's end, without tool results and
    /// sub-agents' text.
    @Test
    void theAnswerToAQueuedPromptIsItsOwnTurn() {
        add(prompt("one"), prompt("two"), text("answer one", false), end(false, ""), text(" answer ", false),
                new Block.ToolCall("t1", "Bash", "{}", "tool output", Block.ToolStatus.DONE, ""),
                new Block.AssistantText("m", 0, "from an agent", false, "t1"), text("two", false), end(true, "failed"));
        assertThat(TranscriptText.answer(transcript, 0)).isEqualTo(new TranscriptText.Turn(true, false, "answer one"));
        assertThat(TranscriptText.answer(transcript, 1))
                .isEqualTo(new TranscriptText.Turn(true, true, "answer\n\ntwo"));
    }

    /// Two prompts taken as one turn share its text, and a turn that has not ended gives its text so far.
    @Test
    void anAnswerWithoutItsOwnTurnEnd() {
        add(prompt("one"), prompt("two"), text("both", false), end(false, ""));
        assertThat(TranscriptText.answer(transcript, 1)).isEqualTo(new TranscriptText.Turn(true, false, "both"));
        add(prompt("three"), text("so far", true));
        assertThat(TranscriptText.answer(transcript, 4)).isEqualTo(new TranscriptText.Turn(false, false, "so far"));
    }

    private static Block prompt(final String text) {
        return new Block.UserPrompt(text, "", "");
    }

    private static Block text(final String text, final boolean streaming) {
        return new Block.AssistantText("m", 0, text, streaming, "");
    }

    private static Block end(final boolean error, final String text) {
        return new Block.TurnEnd(0, 1_500, 2, error, text);
    }

    private TranscriptText.Read read(final int after, final int maxChars) {
        return TranscriptText.read("work", "idle", "Claude", transcript, after, maxChars);
    }

    private void add(final Block... blocks) {
        for (final Block b : blocks) {
            transcript.append(b);
        }
    }
}
