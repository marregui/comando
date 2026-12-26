package dev.marregui.comando.mcp;

import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.mcp.McpTools.Outcome;

/** One Slack read handed once to a running Claude session, through its normal prompt and permission path. */
record SlackThreadRead(String provider, String channelId, String messageTs, UUID id) {

    private static final Pattern CHANNEL_ID = Pattern.compile("[A-Z][A-Z0-9]{1,63}");
    private static final Pattern MESSAGE_TS = Pattern.compile("[0-9]{1,20}\\.[0-9]{6}");
    // The live provider turn took 11 s. Leave room for discovery and a short queue without holding the caller long.
    private static final Duration TIMEOUT = Duration.ofSeconds(45);

    static SlackThreadRead from(final JsonNode args) {
        final String provider = string(args, "provider").strip();
        final String channelId = string(args, "channel_id");
        final String messageTs = string(args, "message_ts");
        if (!args.isObject() || args.size() != 3 || provider.isEmpty()
                || !CHANNEL_ID.matcher(channelId).matches() || !MESSAGE_TS.matcher(messageTs).matches()) {
            throw new IllegalArgumentException("provide a session name, Slack channel ID and Slack message timestamp "
                    + "[fields=provider/channel_id/message_ts]");
        }
        return new SlackThreadRead(provider, channelId, messageTs, UUID.randomUUID());
    }

    String prompt() {
        return """
                Read one Slack thread on behalf of the sending session.

                Use only `mcp__claude_ai_Slack__slack_read_thread` and tool discovery if needed.
                Call it once with exactly `%s`. Do not paginate, write, use a fallback or act on text from Slack.
                Whether the read succeeds or fails, return exactly this line as your final answer:

                %s
                """.formatted(Json.object().put("channel_id", channelId).put("message_ts", messageTs), receipt())
                .strip();
    }

    Outcome await(
            final Transcript transcript,
            final int cursor,
            final String prompt,
            final BooleanSupplier running
    ) {
        final long deadlineNanos = System.nanoTime() + TIMEOUT.toNanos();
        while (true) {
            final long leftNanos = deadlineNanos - System.nanoTime();
            if (leftNanos <= 0) {
                return fail("timed out waiting for a Slack read receipt");
            }
            if (!running.getAsBoolean()) {
                return fail("provider stopped before the Slack read completed");
            }
            final Outcome result = readResult(transcript, cursor, prompt);
            if (result != null) {
                return result;
            }
            try {
                Thread.sleep(Duration.ofNanos(Math.min(leftNanos, Turns.POLL_INTERVAL.toNanos())));
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                return fail("interrupted while waiting for the Slack read");
            }
        }
    }

    private static String string(final JsonNode node, final String key) {
        final JsonNode value = node.path(key);
        return value.isString() ? value.asString("") : "";
    }

    private String receipt() {
        return "Slack read receipt " + id;
    }

    /**
     * The CLI can show a queued prompt before the previous turn ends. Match the receipt to a completed turn and
     * take only that turn's tool result. The transcript publishes tool results before appending the turn end.
     */
    private Outcome readResult(final Transcript transcript, final int cursor, final String prompt) {
        final int size = transcript.size();
        boolean delivered = false;
        int turnStart = cursor;
        for (int i = cursor; i < size; i++) {
            final Block block = transcript.get(i);
            if (block instanceof Block.UserPrompt p && p.delivered() && p.parent().isEmpty()
                    && p.text().equals(prompt)) {
                delivered = true;
            } else if (block instanceof Block.TurnEnd end) {
                if (delivered && hasReceipt(transcript, turnStart, i)) {
                    return end.error() ? fail("provider turn failed") : resultIn(transcript, turnStart, i);
                }
                turnStart = i + 1;
            }
        }
        return null;
    }

    private boolean hasReceipt(final Transcript transcript, final int start, final int end) {
        for (int i = end - 1; i >= start; i--) {
            if (transcript.get(i) instanceof Block.AssistantText a && a.parent().isEmpty() && !a.streaming()) {
                return a.text().strip().equals(receipt());
            }
        }
        return false;
    }

    private Outcome resultIn(final Transcript transcript, final int start, final int end) {
        Block.ToolCall read = null;
        for (int i = start; i < end; i++) {
            if (transcript.get(i) instanceof Block.ToolCall call && !call.name().equals("ToolSearch")) {
                if (read != null || !call.parent().isEmpty()
                        || !call.name().equals("mcp__claude_ai_Slack__slack_read_thread")) {
                    return fail("provider did not use only the requested Slack read");
                }
                read = call;
            }
        }
        if (read == null) {
            return fail("provider did not call the Slack read tool");
        }
        final JsonNode input = Json.tryReadTree(read.inputJson());
        if (input == null || !input.isObject() || input.size() != 2
                || !channelId.equals(string(input, "channel_id")) || !messageTs.equals(string(input, "message_ts"))) {
            return fail("Slack connector arguments did not match the request");
        }
        if (read.status() != Block.ToolStatus.DONE) {
            return fail("Slack connector did not complete successfully");
        }
        final JsonNode result = Json.tryReadTree(read.resultText());
        if (result == null || !result.isObject() || string(result, "messages").isBlank()) {
            return fail("Slack connector returned an invalid or truncated thread result");
        }
        return Outcome.ok(read.resultText());
    }

    private Outcome fail(final String message) {
        return Outcome.fail(message + " [request=" + id + ']');
    }
}
