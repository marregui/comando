package dev.marregui.comando.core.transcript;

import java.time.Instant;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One entry of a session transcript. {@code parent} is the id of the Agent or Skill tool call that started
 * the subagent the block belongs to, empty for the main conversation.
 */
public sealed interface Block {

    String parent();

    /** The wall-clock time of a block whose time is not known, as a stored line without a timestamp. */
    long UNKNOWN_TIME = 0L;

    /**
     * A prompt sent to the session; {@code origin} names the panel, empty for history. {@code atMillis} is when it was
     * sent, epoch milliseconds: comando's clock for a live prompt, the stored line's timestamp for history;
     * {@link #UNKNOWN_TIME} when neither is known. {@code delivered} when comando delivered it from another session or
     * instance, its text headed with the sender; false for the user's own. History's stored lines keep no such mark: a
     * stored prompt is delivered when comando's record of the session's deliveries holds it, and, for a session with
     * no record, when it starts with a sender's header, that header the only mark it has.
     */
    record UserPrompt(String text, String origin, String parent, long atMillis, boolean delivered) implements Block {
        public UserPrompt {
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(origin, "origin");
            Objects.requireNonNull(parent, "parent");
        }

        /** A prompt comando did not deliver from another session or instance. */
        public UserPrompt(final String text, final String origin, final String parent, final long atMillis) {
            this(text, origin, parent, atMillis, false);
        }

        /** A prompt whose time is not known. */
        public UserPrompt(final String text, final String origin, final String parent) {
            this(text, origin, parent, UNKNOWN_TIME);
        }
    }

    /** Assistant text; {@code streaming} while deltas still arrive. */
    record AssistantText(String messageId, int index, String text, boolean streaming, String parent) implements Block {
        public AssistantText {
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(parent, "parent");
        }

        public AssistantText appended(final String delta) {
            return new AssistantText(messageId, index, text + delta, true, parent);
        }

        public AssistantText finished(final String finalText) {
            return new AssistantText(messageId, index, finalText, false, parent);
        }
    }

    /** Thinking; the text is empty when the model's thinking is not displayed. */
    record Thinking(String messageId, int index, String text, long tokens, boolean streaming, String parent) implements Block {
        public Thinking {
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(parent, "parent");
        }
    }

    enum ToolStatus { RUNNING, DONE, ERROR }

    /** A tool call and, once it arrives, its result. */
    record ToolCall(String toolUseId, String name, String inputJson, String resultText, ToolStatus status, String parent) implements Block {
        public ToolCall {
            Objects.requireNonNull(toolUseId, "toolUseId");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(inputJson, "inputJson");
            Objects.requireNonNull(resultText, "resultText");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(parent, "parent");
        }

        public ToolCall withInput(final String json) {
            return new ToolCall(toolUseId, name, json, resultText, status, parent);
        }

        public ToolCall withResult(final String text, final boolean error) {
            return new ToolCall(toolUseId, name, inputJson, text, error ? ToolStatus.ERROR : ToolStatus.DONE, parent);
        }

        public boolean isSubagent() {
            return name.equals("Agent") || name.equals("Task");
        }

        /** An Agent call's result that launched its sub-agent into the background, with the sub-agent's id. */
        private static final Pattern LAUNCHED = Pattern.compile("(?s)\\s*Async agent launched\\b.*?agentId: ([A-Za-z0-9_-]+)");

        /**
         * The id of the sub-agent an Agent call's {@code result} launched into the background ("Async agent launched
         * successfully. … agentId: a58…", Claude Code 2.1.302, undocumented); empty for any other result. Only the
         * launch's own text counts, never a report that quotes one.
         */
        public static String launchedAgent(final String result) {
            final Matcher m = LAUNCHED.matcher(result);
            return m.lookingAt() ? m.group(1) : "";
        }
    }

    enum NoteKind { INIT, COMPACT, HOOK, RETRY, DENIED, INTERRUPT, STATUS, ERROR, COMMAND, INFO }

    /** A system event worth showing: init, compaction, hook output, a retry, a denial. */
    record Note(NoteKind kind, String text, String parent, FailureDiagnostics diagnostics) implements Block {
        public Note(final NoteKind kind, final String text, final String parent) {
            this(kind, text, parent, FailureDiagnostics.NONE);
        }

        public Note {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(parent, "parent");
            Objects.requireNonNull(diagnostics, "diagnostics");
        }
    }

    /** The fields available to copy from a provider interruption. Missing fields are omitted. */
    record FailureDiagnostics(
            String code,
            long atMillis,
            String model,
            String serverVersion,
            String threadId,
            String turnId,
            String requestId,
            String warning
    ) {
        public static final FailureDiagnostics NONE = new FailureDiagnostics("", UNKNOWN_TIME, "", "", "", "", "", "");

        public String text() {
            final StringBuilder text = new StringBuilder("Codex error: ").append(code);
            if (atMillis != UNKNOWN_TIME) {
                text.append("\nTime (UTC): ").append(Instant.ofEpochMilli(atMillis));
            }
            append(text, "Model", model);
            append(text, "App-server version", serverVersion);
            append(text, "Thread ID", threadId);
            append(text, "Turn ID", turnId);
            append(text, "Request ID", requestId);
            append(text, "Warning", warning);
            return text.toString();
        }

        private static void append(final StringBuilder text, final String label, final String value) {
            if (!value.isEmpty()) {
                text.append('\n').append(label).append(": ").append(value);
            }
        }
    }

    /**
     * The {@code result} that ended a turn; or, read from a stored conversation, the end of a turn without its numbers.
     * {@code spanMillis} is how far apart the stored lines of that turn were written, {@link #UNTIMED} for a live turn
     * or when the lines do not say: a stored conversation records no duration, and a span is not one. {@code atMillis} is
     * when the turn ended, epoch milliseconds: comando's clock for a live turn, its last stored line's timestamp for
     * history; {@link #UNKNOWN_TIME} when neither is known.
     */
    record TurnEnd(
            double costUsd,
            long durationMillis,
            int numTurns,
            boolean error,
            String text,
            long spanMillis,
            long atMillis
    ) implements Block {
        /** The duration of a turn read from a stored conversation, which records none. */
        public static final long UNTIMED = -1L;

        public TurnEnd {
            Objects.requireNonNull(text, "text");
        }

        /** The end of a live turn, which has its own duration. */
        public TurnEnd(
                final double costUsd,
                final long durationMillis,
                final int numTurns,
                final boolean error,
                final String text
        ) {
            this(costUsd, durationMillis, numTurns, error, text, UNTIMED, UNKNOWN_TIME);
        }

        /** A turn end whose wall-clock time is not known. */
        public TurnEnd(
                final double costUsd,
                final long durationMillis,
                final int numTurns,
                final boolean error,
                final String text,
                final long spanMillis
        ) {
            this(costUsd, durationMillis, numTurns, error, text, spanMillis, UNKNOWN_TIME);
        }

        /** The same turn end, which happened at {@code millis}. */
        public TurnEnd at(final long millis) {
            return new TurnEnd(costUsd, durationMillis, numTurns, error, text, spanMillis, millis);
        }

        /** A turn of a stored conversation that ended: its last message stopped at the end of the turn. */
        public static TurnEnd stored() {
            return stored(UNTIMED);
        }

        /** {@link #stored()} with the time between the turn's first and last stored lines. */
        public static TurnEnd stored(final long spanMillis) {
            return new TurnEnd(-1.0, UNTIMED, 0, false, "", spanMillis);
        }

        /** False for a turn read from a stored conversation, with no time, cost or count. */
        public boolean timed() {
            return durationMillis != UNTIMED;
        }

        /** How long the turn took: its duration, else its stored span; {@link #UNTIMED} when neither is known. */
        public long tookMillis() {
            return timed() ? durationMillis : spanMillis;
        }

        @Override
        public String parent() {
            return "";
        }
    }
}
