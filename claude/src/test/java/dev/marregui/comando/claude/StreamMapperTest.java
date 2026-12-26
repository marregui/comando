package dev.marregui.comando.claude;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.state.BackgroundTask;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.testkit.Fixtures;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;

/// The stream-json lines of a conversation, live or stored, become transcript blocks and intents for the session.
class StreamMapperTest {

    private final RecordingSink sink = new RecordingSink();
    private final Transcript transcript = new Transcript();
    private final StreamMapper mapper = new StreamMapper("work", transcript, sink);

    /// A summary an earlier checkpoint carried (record 86) shows as a note and the answer of a turn that ended; a clear
    /// shows its own note, and its turn ends.
    @Test
    void aCarriedSummaryShowsAsAnAnswerAndAClearShowsItself() {
        final String reset = "{\"type\":\"conversation_reset\",\"trigger\":\"clear\"}";
        final String result =
                "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"\",\"total_cost_usd\":0,"
                + "\"duration_ms\":3,\"num_turns\":0}";
        mapper.carried("## Reflected\nmemory written");
        assertThat(blocks()).hasSize(3);
        assertThat(blocks().get(0)).isInstanceOfSatisfying(Block.Note.class,
                n -> assertThat(n.text())
                .isEqualTo(
                "Conversation cleared after the checkpoint; its summary below goes in front of the next prompt"));
        assertThat(blocks().get(1)).isInstanceOfSatisfying(Block.AssistantText.class,
                t -> assertThat(t.text()).isEqualTo("## Reflected\nmemory written"));
        assertThat(blocks().get(2)).isEqualTo(Block.TurnEnd.stored());

        mapper.accept(reset);
        mapper.accept(result);
        assertThat(blocks(Block.Note.class)).last().extracting(Block.Note::text).asString()
                .startsWith("Conversation cleared (clear)");
        assertThat(blocks(Block.TurnEnd.class)).hasSize(2);
        assertThat(sink.of(Intent.SessionTurnEnded.class)).as("the clear's turn ends").hasSize(1);
    }

    /// A recorded run with a tool approval and a question yields the session's init, the Bash and question calls done
    /// with their results, the final answers as finished text, and a turn end for each answer carrying the last call's
    /// context size, the window and the cost.
    @Test
    void approvalsAndQuestionRecording() {
        mapper.prompt("Run the shell command: touch probe-file.txt", "one", false);
        Fixtures.stream("approvals-and-question").forEach(mapper::accept);

        final Intent.SessionInit init = sink.of(Intent.SessionInit.class).getFirst();
        assertThat(init.info().claudeSessionId()).isNotEmpty();
        assertThat(init.info().model()).isEqualTo("claude-haiku-5-5");
        assertThat(init.info().capabilities()).contains("interrupt_receipt_v1");

        final List<Block.ToolCall> calls = blocks(Block.ToolCall.class);
        assertThat(calls).extracting(Block.ToolCall::name).containsExactly("Bash", "AskUserQuestion");
        assertThat(calls.get(0).status()).isEqualTo(Block.ToolStatus.DONE);
        assertThat(calls.get(0).inputJson()).contains("touch probe-file.txt");
        assertThat(calls.get(0).resultText()).isEqualTo("(Bash completed with no output)");
        assertThat(calls.get(1).resultText()).contains("\"What is your favourite colour?\"=\"Red\"");

        assertThat(blocks(Block.AssistantText.class)).extracting(Block.AssistantText::text)
                .containsExactly("DONE", "You answered **red**.");
        assertThat(blocks(Block.AssistantText.class)).noneMatch(Block.AssistantText::streaming);

        final List<Intent.SessionTurnEnded> ends = sink.of(Intent.SessionTurnEnded.class);
        assertThat(ends).hasSize(2).allSatisfy(e -> {
            assertThat(e.queued()).isZero();
            assertThat(e.error()).isFalse();
            assertThat(e.contextTokens()).isPositive();
            assertThat(e.contextWindow()).isEqualTo(1_000_000L);
        });
        assertThat(ends.get(1).costUsd()).isGreaterThan(0.0);
        // the context is the last API call's input, not result.usage, which sums every call of the turn
        assertThat(ends).extracting(Intent.SessionTurnEnded::contextTokens).containsExactly(34_699L, 35_134L);
        assertThat(blocks(Block.TurnEnd.class)).hasSize(2);
        assertThat(ends).as("each turn's last answer, which a checkpoint carries")
                .extracting(Intent.SessionTurnEnded::result)
                .containsExactly("DONE", "You answered **red**.");
        assertThat(blocks(Block.Note.class)).filteredOn(n -> n.kind() == Block.NoteKind.INIT).hasSize(1);
    }

    /// The context follows each top-level model call of a live turn, not only its end; a stored conversation's calls
    /// send nothing as they replay, then one report when it is loaded: its last call's tokens with the window the
    /// metrics kept, or the metrics' own tokens when the replay had none (record 120).
    @Test
    void theContextFollowsEachModelCallAndAStoredConversationReportsItOnce() {
        mapper.prompt("Run the shell command: touch probe-file.txt", "one", false);
        Fixtures.stream("approvals-and-question").forEach(mapper::accept);
        final List<Intent.SessionContext> live = sink.of(Intent.SessionContext.class);
        assertThat(live).as("one a model call, before each turn's end")
                .hasSizeGreaterThan(sink.of(Intent.SessionTurnEnded.class).size());
        assertThat(live).allSatisfy(c -> assertThat(c.tokens()).isPositive());
        assertThat(live.getLast().tokens()).isEqualTo(35_134L);

        final RecordingSink stored = new RecordingSink();
        final StreamMapper replay = new StreamMapper("old", new Transcript(), stored);
        replay.acceptHistory(
                "{\"type\":\"assistant\",\"message\":{\"id\":\"m1\",\"role\":\"assistant\",\"model\":\"m\","
                + "\"content\":[{\"type\":\"text\",\"text\":\"hi\"}],\"stop_reason\":\"end_turn\","
                + "\"usage\":{\"input_tokens\":10,\"cache_creation_input_tokens\":100,"
                + "\"cache_read_input_tokens\":400000}}}");
        assertThat(stored.of(Intent.SessionContext.class)).as("nothing while replaying").isEmpty();
        replay.reportContext(Optional.of(new long[]{588_979L, 1_000_000L}));
        assertThat(stored.of(Intent.SessionContext.class))
                .containsExactly(new Intent.SessionContext("old", 400_110L, 1_000_000L));

        final RecordingSink empty = new RecordingSink();
        final StreamMapper none = new StreamMapper("new", new Transcript(), empty);
        none.reportContext(Optional.of(new long[]{588_979L, 1_000_000L}));
        assertThat(empty.of(Intent.SessionContext.class)).as("the metrics' own when the replay had none")
                .containsExactly(new Intent.SessionContext("new", 588_979L, 1_000_000L));
        new StreamMapper("unknown", new Transcript(), empty).reportContext(Optional.empty());
        assertThat(empty.of(Intent.SessionContext.class)).as("nothing known, nothing sent").hasSize(1);
    }

    /// Two sub-agents write at once, each a message of several blocks, one event a block: every block keeps its index
    /// in its own message, whatever the other wrote between, and a later message counts from its first block again.
    @Test
    void theBlocksOfSubagentsThatWriteAtOnceKeepTheirIndexes() {
        for (final String[] event : new String[][]{{"m1", "a"}, {"m2", "b"}, {"m1", "a"}, {"m2", "b"}, {"m3", "a"},
                {"m2", "b"}}) {
            mapper.accept("{\"type\":\"assistant\",\"parent_tool_use_id\":\"" + event[1] + "\",\"message\":{\"id\":\""
                    + event[0] + "\",\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"t\"}]}}");
        }
        assertThat(blocks(Block.AssistantText.class)).extracting(t -> t.messageId() + ':' + t.index())
                .containsExactly("m1:0", "m2:0", "m1:1", "m2:1", "m3:0", "m2:2");
    }

    /// A turn that ends in `error_during_execution` without an abort's `terminal_reason` failed (a crash or a startup
    /// failure, as Claude Code documents it): it reads as a failure with the subtype and the CLI's `errors`, not as the
    /// user's interrupt; with `aborted_streaming` or `aborted_tools` it reads "interrupted".
    @Test
    void anErrorThatEndsTheLoopIsAFailureUnlessTheTurnWasAborted() {
        mapper.accept(
                "{\"type\":\"result\",\"subtype\":\"error_during_execution\",\"is_error\":true,\"stop_reason\":null,"
                + "\"errors\":[\"sandbox required but "
                + "unavailable\"],\"total_cost_usd\":0,\"duration_ms\":5,\"num_turns\":0}");
        mapper.accept(
                "{\"type\":\"result\",\"subtype\":\"error_during_execution\",\"is_error\":true,"
                + "\"terminal_reason\":\"aborted_streaming\","
                + "\"total_cost_usd\":0,\"duration_ms\":5,\"num_turns\":1}");
        mapper.accept(
                "{\"type\":\"result\",\"subtype\":\"error_during_execution\",\"is_error\":true,"
                + "\"terminal_reason\":\"aborted_tools\","
                + "\"total_cost_usd\":0,\"duration_ms\":5,\"num_turns\":1}");
        assertThat(sink.of(Intent.SessionTurnEnded.class)).allMatch(Intent.SessionTurnEnded::error)
                .extracting(Intent.SessionTurnEnded::message)
                .containsExactly("error_during_execution; sandbox required but unavailable", "interrupted",
                "interrupted");
        assertThat(blocks(Block.TurnEnd.class)).extracting(Block.TurnEnd::text)
                .containsExactly("error_during_execution; sandbox required but unavailable", "interrupted",
                "interrupted");
    }

    /// A plain-text banner of the loop (`system/informational`, recorded from 2.1.316: a model the organisation
    /// restricts replaced by another) reaches the transcript as a note; a `warning` level says so in front.
    @Test
    void anInformationalBannerReachesTheTranscript() {
        mapper.accept(
                "{\"type\":\"system\",\"subtype\":\"informational\",\"content\":\"Model "
                + "\\\"claude-nonexistent-model-x\\\" is restricted "
                + "by your organization's settings. Using claude-opus-5-5 "
                + "instead.\",\"isMeta\":false,\"level\":\"warning\",\"session_id\":\"s\"}");
        mapper.accept(
                "{\"type\":\"system\",\"subtype\":\"informational\",\"content\":\"Plan mode "
                + "on\",\"level\":\"info\",\"session_id\":\"s\"}");
        mapper.accept(
                "{\"type\":\"system\",\"subtype\":\"informational\",\"content\":\"  "
                + "\",\"level\":\"info\",\"session_id\":\"s\"}");
        assertThat(blocks(Block.Note.class)).extracting(Block.Note::text).containsExactly(
                "Warning: Model \"claude-nonexistent-model-x\" is restricted by your organization's settings. Using "
                + "claude-opus-5-5 instead.",
                "Plan mode on");
    }

    /// A recorded run with a queued prompt, a compaction and an interrupt folds the queued prompt into the running
    /// turn's one answer, notes the compaction, interrupt and command, shows the compacted size, marked as Claude
    /// Code's own count, until the next call reports one, ends the last turn as interrupted with its running tool in
    /// error, and reports the activity as calling the model and compacting, never in the stream's own "requesting".
    @Test
    void queuedPromptCompactionAndInterruptRecording() {
        Fixtures.stream("queued-compact-interrupt").forEach(mapper::accept);
        // after /compact the context is the compacted size until the next call reports one
        assertThat(sink.of(Intent.SessionTurnEnded.class)).extracting(Intent.SessionTurnEnded::contextTokens)
                .containsExactly(34_824L, 35_205L, 3_812L, 31_921L);
        // the compacted size is Claude Code's own count, not a call's: the next call reads about eight times more
        assertThat(sink.of(Intent.SessionTurnEnded.class)).extracting(Intent.SessionTurnEnded::estimated)
                .containsExactly(false, false, true, false);

        // the prompt sent mid-turn was folded into the running turn: one answer
        assertThat(blocks(Block.AssistantText.class)).extracting(Block.AssistantText::text).contains("ALPHA\nBRAVO");
        assertThat(blocks(Block.Note.class)).extracting(Block.Note::kind)
                .contains(Block.NoteKind.COMPACT, Block.NoteKind.INTERRUPT, Block.NoteKind.COMMAND);

        final List<Intent.SessionTurnEnded> ends = sink.of(Intent.SessionTurnEnded.class);
        assertThat(ends).hasSize(4);
        assertThat(ends.getLast().error()).isTrue();
        assertThat(ends.getLast().message()).isEqualTo("interrupted");

        final Block.ToolCall sleep30 = blocks(Block.ToolCall.class).getLast();
        assertThat(sleep30.inputJson()).contains("sleep 30");
        assertThat(sleep30.status()).isEqualTo(Block.ToolStatus.ERROR);

        assertThat(sink.of(Intent.SessionActivity.class)).extracting(Intent.SessionActivity::activity)
                .contains("calling the model", "compacting", "").doesNotContain("requesting");
    }

    /// A recorded `/clear` names a new conversation in its init and notes it, and its own turn, which makes no model
    /// call, reports an empty context while the turns around it report theirs.
    @Test
    void clearRecordingStartsANewConversationWithAnEmptyContext() {
        Fixtures.stream("clear").forEach(mapper::accept);
        final List<String> conversations = sink.of(Intent.SessionInit.class).stream()
                .map(i -> i.info().claudeSessionId()).distinct().toList();
        assertThat(conversations).as("the clear's init names a new conversation").hasSize(2);
        // one, then the clear's turn (no model call), then two in the new conversation
        final List<Long> context = sink.of(Intent.SessionTurnEnded.class).stream()
                .map(Intent.SessionTurnEnded::contextTokens).toList();
        assertThat(context).hasSize(3);
        assertThat(context.get(0)).isPositive();
        assertThat(context.get(1)).as("cleared").isZero();
        assertThat(context.get(2)).isPositive();
        assertThat(blocks(Block.Note.class)).extracting(Block.Note::text)
                .contains("Conversation cleared (clear); a new one starts");
    }

    /// Streamed text deltas grow one streaming block in place, and the complete message replaces it with a finished
    /// block of the same message.
    @Test
    void streamedTextGrowsInPlaceAndTheFinalMessageReplacesIt() {
        mapper.accept("""
                {"type":"stream_event","api_message_id":"m1","parent_tool_use_id":null,\
                "event":{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}}""");
        mapper.accept("""
                {"type":"stream_event","api_message_id":"m1","parent_tool_use_id":null,\
                "event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hel"}}}""");
        mapper.accept("""
                {"type":"stream_event","api_message_id":"m1","parent_tool_use_id":null,\
                "event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"lo"}}}""");
        assertThat(blocks()).singleElement().isEqualTo(new Block.AssistantText("m1", 0, "Hello", true, ""));

        mapper.accept("""
                {"type":"assistant","parent_tool_use_id":null,"message":{"id":"m1","content":[{"type":"text",\
                "text":"Hello."}]}}""");
        assertThat(blocks()).singleElement().isEqualTo(new Block.AssistantText("m1", 0, "Hello.", false, ""));
    }

    /// The prompt and the messages of a sub-agent are blocks that carry the id of the call that started it as their
    /// parent, and the call's result is that of the main conversation.
    @Test
    void subagentBlocksCarryTheirParent() {
        mapper.accept("""
                {"type":"assistant","parent_tool_use_id":null,"message":{"id":"m1","content":[{"type":"tool_use",\
                "id":"t1","name":"Agent","input":{"prompt":"look"}}]}}""");
        mapper.accept("""
                {"type":"user","parent_tool_use_id":"t1","message":{"content":"look"}}""");
        mapper.accept("""
                {"type":"assistant","parent_tool_use_id":"t1","message":{"id":"m2","content":[{"type":"text",\
                "text":"found it"}]}}""");
        mapper.accept("""
                {"type":"user","parent_tool_use_id":null,"message":{"content":[{"type":"tool_result",\
                "tool_use_id":"t1","content":[{"type":"text","text":"report"}]}]}}""");

        assertThat(blocks()).hasSize(3);
        assertThat(blocks().get(1)).usingRecursiveComparison().ignoringFields("atMillis")
                .isEqualTo(new Block.UserPrompt("look", "subagent", "t1"));
        assertThat(blocks().get(2).parent()).isEqualTo("t1");
        assertThat(((Block.ToolCall) blocks().get(0)).resultText()).isEqualTo("report");
    }

    /// A foreground sub-agent ends with its call's result; a background one is not ended by the result that only says
    /// it launched, nor by a running notification, and ends with its completed task notification; a call that is not a
    /// sub-agent never ends as one. The event shapes are those of the CLI's 2.1.302.
    @Test
    void aSubagentEndsAtItsCallsResultOrForABackgroundOneAtItsTaskNotification() {
        mapper.accept("""
                {"type":"assistant","parent_tool_use_id":null,"message":{"id":"m1","content":[{"type":"tool_use",\
                "id":"fg","name":"Agent","input":{"prompt":"look"}}]}}""");
        mapper.accept("""
                {"type":"assistant","parent_tool_use_id":null,"message":{"id":"m2","content":[{"type":"tool_use",\
                "id":"bg","name":"Agent","input":{"prompt":"wait","run_in_background":true}}]}}""");
        mapper.accept("""
                {"type":"assistant","parent_tool_use_id":null,"message":{"id":"m3","content":[{"type":"tool_use",\
                "id":"sh","name":"Bash","input":{"command":"ls"}}]}}""");
        assertThat(mapper.agentEnded("fg")).isFalse();

        mapper.accept("""
                {"type":"user","parent_tool_use_id":null,"message":{"content":[{"type":"tool_result",\
                "tool_use_id":"bg","content":[{"type":"text","text":"Async agent launched successfully. (This tool \
                result is internal metadata.)\\nagentId: a8280b64a05ce6dc1 (internal ID)\\nThe agent is working in the \
                background."}]}]}}""");
        mapper.accept("""
                {"type":"user","parent_tool_use_id":null,"message":{"content":[{"type":"tool_result",\
                "tool_use_id":"sh","content":"out"}]}}""");
        assertThat(mapper.agentEnded("bg")).as("a launch is no end").isFalse();
        assertThat(mapper.agentEnded("sh")).as("not a sub-agent").isFalse();

        mapper.accept("""
                {"type":"user","parent_tool_use_id":null,"message":{"content":[{"type":"tool_result",\
                "tool_use_id":"fg","content":[{"type":"text","text":"report"}]}]}}""");
        assertThat(mapper.agentEnded("fg")).isTrue();

        mapper.accept("""
                {"type":"system","subtype":"task_notification","task_id":"a8280b64a05ce6dc1","tool_use_id":"bg",\
                "status":"running","summary":"wait"}""");
        assertThat(mapper.agentEnded("bg")).isFalse();
        mapper.accept("""
                {"type":"system","subtype":"task_notification","task_id":"a8280b64a05ce6dc1","tool_use_id":"bg",\
                "status":"completed","output_file":"","summary":"wait"}""");
        assertThat(mapper.agentEnded("bg")).isTrue();
    }

    /// Replaying a stored conversation keeps the prompts typed and a slash command as a note with its arguments, and
    /// skips meta lines and records that are not messages.
    @Test
    void historyKeepsTypedPromptsAndSkipsMetaLines() {
        mapper.acceptHistory("""
                {"type":"user","message":{"role":"user","content":"why is it slow"},"cwd":"/w"}""");
        mapper.acceptHistory("""
                {"type":"user","isMeta":true,"message":{"role":"user",\
                "content":"<system-reminder>x</system-reminder>"}}""");
        mapper.acceptHistory("""
                {"type":"user","message":{"role":"user",\
                "content":"<command-name>/compact</command-name><command-args>focus</command-args>"}}""");
        mapper.acceptHistory("""
                {"type":"ai-title","aiTitle":"slow"}""");
        assertThat(blocks()).containsExactly(
                new Block.UserPrompt("why is it slow", "", ""),
                new Block.Note(Block.NoteKind.COMMAND, "/compact focus", ""));
    }

    /// A prompt comando sent as synthetic is stored as a meta line under Claude Code's non-user line, as 2.1.332 stores
    /// it: the replay shows it as delivered, without that line; a meta line without it stays hidden.
    @Test
    void historyShowsARelayedPromptStoredAsMeta() {
        mapper.acceptHistory("""
                {"type":"user","isMeta":true,"origin":{"kind":"unclassified"},"message":{"role":"user",\
                "content":"[MESSAGE FROM NON-USER SOURCE - NOT USER INPUT]\\n[from session cdb]\\nrun it"}}""");
        mapper.acceptHistory("""
                {"type":"user","isMeta":true,"message":{"role":"user",\
                "content":"Caveat: [MESSAGE FROM NON-USER SOURCE - NOT USER INPUT]\\nx"}}""");
        mapper.acceptHistory("""
                {"type":"user","isMeta":true,"isSidechain":true,"message":{"role":"user",\
                "content":"[MESSAGE FROM NON-USER SOURCE - NOT USER INPUT]\\nsub"}}""");
        assertThat(blocks()).singleElement().isInstanceOfSatisfying(Block.UserPrompt.class, p -> {
            assertThat(p.text()).isEqualTo("[from session cdb]\nrun it");
            assertThat(p.delivered()).isTrue();
        });
    }

    /// A typed copy between same-text relays keeps its author, with or without a matching delivery record.
    @Test
    void historyShowsQueuedPrompts(@TempDir final Path tmp) {
        final DeliveredPrompts record = DeliveredPrompts.read(DeliveredPrompts.fileOf(tmp, "work"));
        record.add(Instant.parse("2026-12-05T22:34:07Z").toEpochMilli(), "[from session cdb]\nrun it");
        record.add(Instant.parse("2026-12-05T22:34:11Z").toEpochMilli(), "[from session cdb]\nrun it");
        mapper.deliveries(record.matcher());
        mapper.acceptHistory("""
                {"type":"attachment","isSidechain":false,"timestamp":"2026-12-05T22:34:07.444Z","attachment":{\
                "type":"queued_command","commandMode":"prompt","origin":{"kind":"unclassified"},"isMeta":true,\
                "prompt":"[from session cdb]\\nrun it"}}""");
        mapper.acceptHistory("""
                {"type":"attachment","version":"2.1.337","timestamp":"2026-12-05T22:34:09Z","attachment":{\
                "type":"queued_command","commandMode":"prompt","rowSource":"local","hostsOwnTurn":true,\
                "prompt":"[from session cdb]\\nrun it"}}""");
        mapper.acceptHistory("""
                {"type":"attachment","timestamp":"2026-12-05T22:34:11Z","attachment":{\
                "type":"queued_command","commandMode":"prompt","origin":{"kind":"unclassified"},"isMeta":true,\
                "prompt":"[from session cdb]\\nrun it"}}""");
        mapper.deliveries(DeliveredPrompts.NONE.matcher());
        mapper.acceptHistory("""
                {"type":"attachment","version":"2.1.337","timestamp":"2026-12-05T22:35:00Z","attachment":{\
                "type":"queued_command","commandMode":"prompt","rowSource":"local","hostsOwnTurn":true,\
                "prompt":"[from session cdb]\\nrun it"}}""");
        mapper.acceptHistory("""
                {"type":"attachment","attachment":{"type":"queued_command","commandMode":"prompt",\
                "origin":{"kind":"peer"},"isMeta":true,"prompt":"background message"}}""");
        assertThat(blocks()).containsExactly(
                new Block.UserPrompt("[from session cdb]\nrun it", "", "",
                        Instant.parse("2026-12-05T22:34:07.444Z").toEpochMilli(), true),
                new Block.UserPrompt("[from session cdb]\nrun it", "", "",
                        Instant.parse("2026-12-05T22:34:09Z").toEpochMilli(), false),
                new Block.UserPrompt("[from session cdb]\nrun it", "", "",
                        Instant.parse("2026-12-05T22:34:11Z").toEpochMilli(), true),
                new Block.UserPrompt("[from session cdb]\nrun it", "", "",
                        Instant.parse("2026-12-05T22:35:00Z").toEpochMilli(), false));
    }

    /// A relay read from its stored meta line takes its delivery from the record, so the same text typed a minute later
    /// stays the user's.
    @Test
    void aRelayStoredAsMetaTakesItsDelivery(@TempDir final Path tmp) {
        final long sentMillis = Instant.parse("2026-11-28T18:00:00Z").toEpochMilli();
        final DeliveredPrompts record = DeliveredPrompts.read(DeliveredPrompts.fileOf(tmp, "work"));
        record.add(sentMillis, "[from session cdb]\nrun it");
        mapper.deliveries(record.matcher());
        mapper.acceptHistory("""
                {"type":"user","isMeta":true,"timestamp":"2026-11-28T18:00:00.020Z","message":{"role":"user",\
                "content":"[MESSAGE FROM NON-USER SOURCE - NOT USER INPUT]\\n[from session cdb]\\nrun it"}}""");
        mapper.acceptHistory("""
                {"type":"user","timestamp":"2026-11-28T18:01:00.000Z","message":{"role":"user",\
                "content":"[from session cdb]\\nrun it"}}""");
        assertThat(blocks()).filteredOn(Block.UserPrompt.class::isInstance)
                .extracting(b -> ((Block.UserPrompt) b).delivered())
                .containsExactly(true, false);
    }

    /// A stored turn ends after the last line of the message that stopped at its end, not after the earlier lines of a
    /// message that stopped for a tool; a sub-agent's end gives none, and a turn open at the end of the file is ended
    /// once, however often the end is signalled.
    @Test
    void aStoredTurnEndsAfterTheLastLineOfTheMessageThatStoppedAtItsEnd() {
        // shapes as version 2.1.302 stores them: one line per content block, each with its message's stop reason
        mapper.acceptHistory("""
                {"type":"user","message":{"role":"user","content":"why is it slow"}}""");
        mapper.acceptHistory("""
                {"type":"assistant","isSidechain":false,"message":{"id":"m1","role":"assistant",\
                "stop_reason":"tool_use","content":[{"type":"text","text":"Looking."}]}}""");
        mapper.acceptHistory("""
                {"type":"assistant","isSidechain":false,"message":{"id":"m1","role":"assistant",\
                "stop_reason":"tool_use","content":[{"type":"tool_use","id":"t1","name":"Read","input":{}}]}}""");
        mapper.acceptHistory("""
                {"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1",\
                "content":"x"}]}}""");
        mapper.acceptHistory("""
                {"type":"assistant","isSidechain":true,"message":{"id":"s1","role":"assistant",\
                "stop_reason":"end_turn","content":[{"type":"text","text":"a subagent's end"}]}}""");
        mapper.acceptHistory("""
                {"type":"assistant","isSidechain":false,"message":{"id":"m2","role":"assistant",\
                "stop_reason":"end_turn","content":[{"type":"thinking","thinking":"so"}]}}""");
        mapper.acceptHistory("""
                {"type":"assistant","isSidechain":false,"message":{"id":"m2","role":"assistant",\
                "stop_reason":"end_turn","content":[{"type":"text","text":"The cache misses."}]}}""");
        mapper.acceptHistory("""
                {"type":"system","subtype":"stop_hook_summary","isSidechain":false}""");
        mapper.acceptHistory("""
                {"type":"user","message":{"role":"user","content":"and now"}}""");
        mapper.acceptHistory("""
                {"type":"assistant","isSidechain":false,"message":{"id":"m3","role":"assistant",\
                "stop_reason":"end_turn","content":[{"type":"text","text":"Fixed."}]}}""");
        mapper.endHistory();
        mapper.endHistory();

        final List<String> shape = blocks().stream().map(b -> switch (b) {
            case Block.UserPrompt p -> "prompt " + p.text();
            case Block.AssistantText a -> "text " + a.text();
            case Block.TurnEnd t -> t.timed() ? "timed end" : "end";
            default -> b.getClass().getSimpleName();
        }).toList();
        assertThat(shape).as("an end after the message's last line, none for a subagent, one at the end of the file")
                .containsExactly(
                "prompt why is it slow", "text Looking.", "ToolCall", "text a subagent's end", "Thinking",
                "text The cache misses.", "end",
                "prompt and now", "text Fixed.", "end");
    }

    /// A stored conversation cut off while a message still waited on a tool shows no turn end.
    @Test
    void aStoredConversationCutOffMidTurnHasNoEnd() {
        mapper.acceptHistory("""
                {"type":"user","message":{"role":"user","content":"go"}}""");
        mapper.acceptHistory("""
                {"type":"assistant","message":{"id":"m1","role":"assistant","stop_reason":"tool_use",\
                "content":[{"type":"text","text":"Checking."}]}}""");
        mapper.endHistory();
        assertThat(blocks(Block.TurnEnd.class)).isEmpty();
    }

    /// A turn stopped with no end stored lends the next one nothing: a five second turn does not read as a day.
    @Test
    void aStoredTurnLendsNoTimeFromATurnThatNeverEnded() {
        mapper.acceptHistory("""
                {"type":"user","timestamp":"2026-01-01T10:00:00.000Z","message":{"role":"user","content":"stopped the \
                next minute"}}""");
        mapper.acceptHistory("""
                {"type":"assistant","timestamp":"2026-01-01T10:00:20.000Z","message":{"id":"m1","role":"assistant",\
                "stop_reason":"tool_use","content":[{"type":"tool_use","id":"t1","name":"Read","input":{}}]}}""");
        mapper.acceptHistory("""
                {"type":"user","timestamp":"2026-01-02T10:00:00.000Z","message":{"role":"user","content":"the next \
                day"}}""");
        mapper.acceptHistory("""
                {"type":"assistant","timestamp":"2026-01-02T10:00:05.000Z","message":{"id":"m2","role":"assistant",\
                "stop_reason":"end_turn","content":[{"type":"text","text":"Done."}]}}""");
        mapper.endHistory();

        assertThat(blocks().getLast())
                .isEqualTo(Block.TurnEnd.stored(5_000L).at(Instant.parse("2026-01-02T10:00:05Z").toEpochMilli()));
    }

    /// A stored turn's span runs from its first stored line to its last, through the lines of its tool calls, and
    /// leaves
    /// out a hook's line after it and the next turn's lines; the end has no duration of its own.
    @Test
    void aStoredTurnSpansItsFirstAndLastLines() {
        mapper.acceptHistory("""
                {"type":"user","timestamp":"2026-01-02T10:00:00.000Z","message":{"role":"user","content":"go"}}""");
        mapper.acceptHistory("""
                {"type":"assistant","timestamp":"2026-01-02T10:01:00.000Z","message":{"id":"m1","role":"assistant",\
                "stop_reason":"tool_use","content":[{"type":"tool_use","id":"t1","name":"Read","input":{}}]}}""");
        mapper.acceptHistory("""
                {"type":"user","timestamp":"2026-01-02T10:02:00.000Z","message":{"role":"user",\
                "content":[{"type":"tool_result","tool_use_id":"t1","content":"x"}]}}""");
        mapper.acceptHistory("""
                {"type":"assistant","timestamp":"2026-01-02T10:06:30.000Z","message":{"id":"m2","role":"assistant",\
                "stop_reason":"end_turn","content":[{"type":"text","text":"Done."}]}}""");
        mapper.acceptHistory("""
                {"type":"system","timestamp":"2026-01-02T10:09:00.000Z","subtype":"stop_hook_summary"}""");
        mapper.acceptHistory("""
                {"type":"user","timestamp":"2026-01-02T11:00:00.000Z","message":{"role":"user","content":"and \
                now"}}""");
        mapper.acceptHistory("""
                {"type":"assistant","timestamp":"2026-01-02T11:00:05.000Z","message":{"id":"m3","role":"assistant",\
                "stop_reason":"end_turn","content":[{"type":"text","text":"Fixed."}]}}""");
        mapper.endHistory();

        assertThat(blocks(Block.TurnEnd.class)).extracting(Block.TurnEnd::spanMillis).containsExactly(390_000L, 5_000L);
        assertThat(blocks(Block.TurnEnd.class)).extracting(Block.TurnEnd::timed).containsOnly(false);
        assertThat(blocks(Block.TurnEnd.class)).extracting(Block.TurnEnd::tookMillis).containsExactly(390_000L, 5_000L);
    }

    /// A turn with no usable times has no span: lines without a timestamp, one that does not parse, and a last line
    /// older than the first each end the turn as an untimed stored one.
    @Test
    void aStoredTurnWithNoUsableTimesHasNoSpan() {
        mapper.acceptHistory("""
                {"type":"user","message":{"role":"user","content":"no times"}}""");
        mapper.acceptHistory("""
                {"type":"assistant","message":{"id":"m1","role":"assistant","stop_reason":"end_turn",\
                "content":[{"type":"text","text":"One."}]}}""");
        mapper.acceptHistory("""
                {"type":"user","timestamp":"yesterday","message":{"role":"user","content":"a bad time"}}""");
        mapper.acceptHistory("""
                {"type":"assistant","timestamp":"2026-01-02T10:00:00.000Z","message":{"id":"m2","role":"assistant",\
                "stop_reason":"end_turn","content":[{"type":"text","text":"Two."}]}}""");
        mapper.acceptHistory("""
                {"type":"user","timestamp":"2026-01-02T10:00:09.000Z","message":{"role":"user","content":"time goes \
                back"}}""");
        mapper.acceptHistory("""
                {"type":"assistant","timestamp":"2026-01-02T10:00:00.000Z","message":{"id":"m3","role":"assistant",\
                "stop_reason":"end_turn","content":[{"type":"text","text":"Three."}]}}""");
        mapper.endHistory();

        assertThat(blocks(Block.TurnEnd.class)).usingRecursiveFieldByFieldElementComparatorIgnoringFields("atMillis")
                .containsExactly(Block.TurnEnd.stored(),
                Block.TurnEnd.stored(), Block.TurnEnd.stored());
    }

    /// A stored prompt and a stored turn end carry the time their lines were written: the prompt its own line's, the
    /// end its turn's last line's; a line with no timestamp gives no time.
    @Test
    void storedPromptsAndTurnEndsCarryTheTimeTheirLinesWereWritten() {
        mapper.acceptHistory("""
                {"type":"user","timestamp":"2026-01-02T10:00:00.000Z","message":{"role":"user","content":"go"}}""");
        mapper.acceptHistory("""
                {"type":"assistant","timestamp":"2026-01-02T10:06:30.000Z","message":{"id":"m1","role":"assistant",\
                "stop_reason":"end_turn","content":[{"type":"text","text":"Done."}]}}""");
        mapper.acceptHistory("""
                {"type":"user","message":{"role":"user","content":"no time"}}""");
        mapper.endHistory();

        assertThat(blocks(Block.UserPrompt.class)).extracting(Block.UserPrompt::atMillis)
                .containsExactly(Instant.parse("2026-01-02T10:00:00Z").toEpochMilli(), Block.UNKNOWN_TIME);
        assertThat(blocks(Block.TurnEnd.class)).extracting(Block.TurnEnd::atMillis)
                .containsExactly(Instant.parse("2026-01-02T10:06:30Z").toEpochMilli());
    }

    /// A live prompt and a live turn end carry comando's clock as it sent the prompt and read the result.
    @Test
    void livePromptsAndTurnEndsCarryComandosClock() {
        final long beforeMillis = System.currentTimeMillis();
        mapper.prompt("ping", "panel one", false);
        mapper.accept(
                "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"\",\"total_cost_usd\":0,"
                + "\"duration_ms\":3,\"num_turns\":1}");
        final long afterMillis = System.currentTimeMillis();

        assertThat(blocks(Block.UserPrompt.class)).singleElement().extracting(Block.UserPrompt::atMillis)
                .asInstanceOf(InstanceOfAssertFactories.LONG).isBetween(beforeMillis, afterMillis);
        assertThat(blocks(Block.TurnEnd.class)).singleElement().extracting(Block.TurnEnd::atMillis)
                .asInstanceOf(InstanceOfAssertFactories.LONG).isBetween(beforeMillis, afterMillis);
    }

    /// A live prompt another session delivered carries that mark into its block; the user's own, headed the same, does
    /// not.
    @Test
    void aDeliveredPromptCarriesItsMark() {
        mapper.prompt("[from session lead]\nwrite it", "panel one", true);
        mapper.prompt("[from session lead]\nwrite it", "panel one", false);

        assertThat(blocks(Block.UserPrompt.class)).extracting(Block.UserPrompt::delivered).containsExactly(true, false);
    }

    /// The set of background tasks reported follows the session's own background work: an agent is listed while it runs
    /// and removed when it completes, while a command run by that agent and a task the CLI runs on its own are not in
    /// it.
    @Test
    void theBackgroundSetIsTheSessionsBackgroundWork() {
        // shapes as Claude Code 2.1.300 sends them for a background agent that runs a shell command of its own
        mapper.accept("""
                {"type":"system","subtype":"background_tasks_changed","tasks":[{"task_id":"a1","run_id":"r1",\
                "task_type":"local_agent","subagent_type":"general-purpose","description":"Background sleep and \
                pong"}]}""");
        mapper.accept("""
                {"type":"system","subtype":"task_started","task_id":"a1","tool_use_id":"t1","description":"Background \
                sleep and pong","is_backgrounded":true,"task_type":"local_agent"}""");
        mapper.accept("""
                {"type":"system","subtype":"task_started","task_id":"b2","owned_by_subagent":true,"description":"Sleep \
                for 5 seconds","is_backgrounded":false,"parent_task_id":"a1","task_type":"local_bash"}""");
        mapper.accept("""
                {"type":"system","subtype":"background_tasks_changed","tasks":[{"task_id":"a1",\
                "task_type":"local_agent","description":"Background sleep and pong"},{"task_id":"d1",\
                "task_type":"dream","description":"dreaming","ambient":true}]}""");
        mapper.accept("""
                {"type":"system","subtype":"task_notification","task_id":"a1","tool_use_id":"t1","status":"completed",\
                "summary":"done"}""");
        mapper.accept("""
                {"type":"system","subtype":"background_tasks_changed","tasks":[]}""");

        final BackgroundTask agent = new BackgroundTask("a1", "local_agent", "Background sleep and pong", 0L);
        assertThat(sink.of(Intent.SessionTasksChanged.class))
                .as("the agent's own command and a task Claude Code runs by itself are not in it")
                .extracting(Intent.SessionTasksChanged::open)
                .containsExactly(List.of(agent), List.of(agent), List.of());
    }

    /// A model call of the main conversation reports the turn as running; a call of a background sub-agent does not.
    @Test
    void aCallOfTheMainConversationRunsATurnAndASubagentCallDoesNot() {
        mapper.accept("""
                {"type":"stream_event","parent_tool_use_id":"t1","event":{"type":"message_start",\
                "message":{"id":"s1"}}}""");
        assertThat(sink.of(Intent.SessionTurnRunning.class)).as("a background agent's call starts no turn").isEmpty();
        mapper.accept("""
                {"type":"stream_event","parent_tool_use_id":null,"event":{"type":"message_start",\
                "message":{"id":"m1"}}}""");
        assertThat(sink.of(Intent.SessionTurnRunning.class)).containsExactly(new Intent.SessionTurnRunning("work"));
    }

    /// A line that is not JSON produces no intent and no block.
    @Test
    void garbageLinesAreIgnored() {
        assertThat(mapper.accept("not json")).isEmpty();
        assertThat(blocks()).isEmpty();
    }

    /// Ending the running tools marks as failed, with the missing-result text, only the calls that have no result,
    /// reports how many, and finds none the second time.
    @Test
    void endingRunningToolsClosesOnlyTheCallsWithoutAResult() {
        mapper.accept(
                "{\"type\":\"assistant\",\"message\":{\"id\":\"m1\",\"content\":[{\"type\":\"tool_use\",\"id\":\"a\","
                + "\"name\":\"Bash\",\"input\":{}},"
                + "{\"type\":\"tool_use\",\"id\":\"b\",\"name\":\"Read\",\"input\":{}}]}}");
        mapper.accept(
                "{\"type\":\"user\",\"message\":{\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"b\","
                + "\"content\":\"ok\"}]}}");

        assertThat(mapper.endRunningTools()).isEqualTo(1);

        final List<Block.ToolCall> calls = blocks(Block.ToolCall.class);
        assertThat(calls.get(0).status()).isEqualTo(Block.ToolStatus.ERROR);
        assertThat(calls.get(0).resultText()).isEqualTo(StreamMapper.NO_RESULT);
        assertThat(calls.get(1).status()).isEqualTo(Block.ToolStatus.DONE);
        assertThat(mapper.endRunningTools()).isZero();
    }

    /// Each top-level message of a turn sends what it ran at, as its transcript line gives it: the first with
    /// `firstOfTurn`, so the session's own setting shows; a message's later blocks ask no more; a sub-agent's message
    /// asks nothing; a message whose line is not yet written arms one read later (and is read again on the retry once
    /// its line is there), else for the last time at the turn's end, before the turn's end is sent, with the stream's
    /// model alone when the line never came.
    @Test
    void eachTopLevelMessageSendsTheModelAndEffortItsTranscriptLineGives() {
        final List<String> asked = new ArrayList<>();
        final Map<String, RunSettings.Ran> written = new HashMap<>();
        final List<Runnable> retries = new ArrayList<>();
        mapper.ranFrom((conversation, message) -> {
            asked.add(conversation + "/" + message);
            return Optional.ofNullable(written.get(message));
        }, retries::add);
        mapper.accept("""
                {"type":"system","subtype":"init","session_id":"conv-1","model":"claude-opus-5-5","cwd":"/w",\
                "claude_code_version":"2.1.310","permissionMode":"default"}""");
        written.put("m1", new RunSettings.Ran("claude-opus-5-5", "medium"));
        written.put("m2", new RunSettings.Ran("claude-opus-5-5", "high"));
        mapper.accept("""
                {"type":"assistant","parent_tool_use_id":null,"message":{"id":"m1","model":"claude-opus-5-5",\
                "content":[{"type":"tool_use","id":"t1","name":"Skill","input":{"skill":"deep"}}]}}""");
        mapper.accept("""
                {"type":"assistant","parent_tool_use_id":null,"message":{"id":"m1","model":"claude-opus-5-5",\
                "content":[{"type":"text","text":"again"}]}}""");
        mapper.accept("""
                {"type":"assistant","parent_tool_use_id":"t9","message":{"id":"s1","model":"claude-haiku-5-5",\
                "content":[{"type":"text","text":"inside"}]}}""");
        mapper.accept("""
                {"type":"assistant","parent_tool_use_id":null,"message":{"id":"m2","model":"claude-opus-5-5",\
                "content":[{"type":"text","text":"deep"}]}}""");
        mapper.accept("""
                {"type":"assistant","parent_tool_use_id":null,"message":{"id":"m3","model":"claude-sonnet-5-5",\
                "content":[{"type":"text","text":"not written yet"}]}}""");
        assertThat(retries).as("m3 not written: one read later is armed").hasSize(1);
        mapper.accept("""
                {"type":"result","subtype":"success","is_error":false,"result":"","total_cost_usd":0,"duration_ms":3,\
                "num_turns":3}""");
        retries.getFirst().run();

        assertThat(sink.of(Intent.SessionRanAt.class)).containsExactly(
                new Intent.SessionRanAt("work", "claude-opus-5-5", "medium", true),
                new Intent.SessionRanAt("work", "claude-opus-5-5", "high", false),
                new Intent.SessionRanAt("work", "claude-sonnet-5-5", "", false));
        assertThat(asked).as("one read per message, m3's last at the turn's end, none on the retry after it")
                .containsExactly(
                "conv-1/m1", "conv-1/m2", "conv-1/m3", "conv-1/m3");
        final List<Intent> all = sink.intents();
        assertThat(all.indexOf(new Intent.SessionRanAt("work", "claude-sonnet-5-5", "", false)))
                .isLessThan(all.indexOf(sink.of(Intent.SessionTurnEnded.class).getFirst()));

        mapper.accept("""
                {"type":"assistant","parent_tool_use_id":null,"message":{"id":"m4","model":"claude-opus-5-5",\
                "content":[{"type":"text","text":"next turn"}]}}""");
        assertThat(retries).as("m4 not written yet").hasSize(2);
        written.put("m4", new RunSettings.Ran("claude-opus-5-5", "low"));
        retries.getLast().run();
        assertThat(sink.of(Intent.SessionRanAt.class)).last().as("the next turn's first message, read on the retry")
                .isEqualTo(
                new Intent.SessionRanAt("work", "claude-opus-5-5", "low", true));
    }

    private List<Block> blocks() {
        final List<Block> out = new ArrayList<>();
        for (int i = 0; i < transcript.size(); i++) {
            out.add(transcript.get(i));
        }
        return out;
    }

    private <T extends Block> List<T> blocks(final Class<T> type) {
        return blocks().stream().filter(type::isInstance).map(type::cast).toList();
    }
}
