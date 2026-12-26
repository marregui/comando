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

    /** The wall-clock time of a block whose time is not known, as a stored line without a timestamp. */
    long UNKNOWN_TIME = 0L;

    String parent();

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
    final class AssistantText implements Block {
        // a class, not a record: a record would hold the text as a string, copied whole for each delta
        private final String messageId;
        private final int index;
        private final StreamedText text;
        private final boolean streaming;
        private final String parent;

        public AssistantText(
                final String messageId,
                final int index,
                final String text,
                final boolean streaming,
                final String parent
        ) {
            this(messageId, index, new StreamedText(text), streaming, parent);
        }

        private AssistantText(
                final String messageId,
                final int index,
                final StreamedText text,
                final boolean streaming,
                final String parent
        ) {
            this.messageId = Objects.requireNonNull(messageId, "messageId");
            this.index = index;
            this.text = text;
            this.streaming = streaming;
            this.parent = Objects.requireNonNull(parent, "parent");
        }

        public String messageId() {
            return messageId;
        }

        public int index() {
            return index;
        }

        public String text() {
            return text.toString();
        }

        public boolean streaming() {
            return streaming;
        }

        @Override
        public String parent() {
            return parent;
        }

        public AssistantText appended(final String delta) {
            return new AssistantText(messageId, index, text.plus(delta), true, parent);
        }

        public AssistantText finished(final String finalText) {
            return new AssistantText(messageId, index, finalText, false, parent);
        }

        @Override
        public boolean equals(final Object o) {
            return o instanceof AssistantText that && index == that.index && streaming == that.streaming
                    && messageId.equals(that.messageId) && parent.equals(that.parent) && text().equals(that.text());
        }

        @Override
        public int hashCode() {
            return Objects.hash(messageId, index, text(), streaming, parent);
        }

        @Override
        public String toString() {
            return "AssistantText[messageId=" + messageId + ", index=" + index + ", text=" + text + ", streaming="
                    + streaming + ", parent=" + parent + ']';
        }
    }

    /** Thinking; the text is empty when the model's thinking is not displayed. */
    final class Thinking implements Block {
        // a class for the reason AssistantText is one
        private final String messageId;
        private final int index;
        private final StreamedText text;
        private final long tokens;
        private final boolean streaming;
        private final String parent;

        public Thinking(
                final String messageId,
                final int index,
                final String text,
                final long tokens,
                final boolean streaming,
                final String parent
        ) {
            this(messageId, index, new StreamedText(text), tokens, streaming, parent);
        }

        private Thinking(
                final String messageId,
                final int index,
                final StreamedText text,
                final long tokens,
                final boolean streaming,
                final String parent
        ) {
            this.messageId = Objects.requireNonNull(messageId, "messageId");
            this.index = index;
            this.text = text;
            this.tokens = tokens;
            this.streaming = streaming;
            this.parent = Objects.requireNonNull(parent, "parent");
        }

        public String messageId() {
            return messageId;
        }

        public int index() {
            return index;
        }

        public String text() {
            return text.toString();
        }

        public long tokens() {
            return tokens;
        }

        public boolean streaming() {
            return streaming;
        }

        @Override
        public String parent() {
            return parent;
        }

        public Thinking appended(final String delta, final long newTokens) {
            return new Thinking(messageId, index, text.plus(delta), newTokens, true, parent);
        }

        @Override
        public boolean equals(final Object o) {
            return o instanceof Thinking that && index == that.index && tokens == that.tokens
                    && streaming == that.streaming && messageId.equals(that.messageId) && parent.equals(that.parent)
                    && text().equals(that.text());
        }

        @Override
        public int hashCode() {
            return Objects.hash(messageId, index, text(), tokens, streaming, parent);
        }

        @Override
        public String toString() {
            return "Thinking[messageId=" + messageId + ", index=" + index + ", text=" + text + ", tokens=" + tokens
                    + ", streaming=" + streaming + ", parent=" + parent + ']';
        }
    }

    enum ToolStatus { RUNNING, DONE, ERROR }

    /** A tool call and, once it arrives, its result. */
    record ToolCall(String toolUseId, String name, String inputJson, String resultText, ToolStatus status,
            String parent) implements Block {
        /** An Agent call's result that launched its sub-agent into the background, with the sub-agent's id. */
        private static final Pattern LAUNCHED = Pattern.compile("(?s)\\s*Async agent launched\\b.*?agentId: "
                + "([A-Za-z0-9_-]+)");

        public ToolCall {
            Objects.requireNonNull(toolUseId, "toolUseId");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(inputJson, "inputJson");
            Objects.requireNonNull(resultText, "resultText");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(parent, "parent");
        }

        /**
         * The id of the sub-agent an Agent call's {@code result} launched into the background ("Async agent launched
         * successfully. … agentId: a58…", Claude Code 2.1.302, undocumented); empty for any other result. Only the
         * launch's own text counts, never a report that quotes one.
         */
        public static String launchedAgent(final String result) {
            final Matcher m = LAUNCHED.matcher(result);
            return m.lookingAt() ? m.group(1) : "";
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
     * or when the lines do not say: a stored conversation records no duration, and a span is not one. {@code atMillis}
     * is when the turn ended, epoch milliseconds: comando's clock for a live turn, its last stored line's timestamp for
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

        /** A turn of a stored conversation that ended: its last message stopped at the end of the turn. */
        public static TurnEnd stored() {
            return stored(UNTIMED);
        }

        /** {@link #stored()} with the time between the turn's first and last stored lines. */
        public static TurnEnd stored(final long spanMillis) {
            return new TurnEnd(-1.0, UNTIMED, 0, false, "", spanMillis);
        }

        /** The same turn end, which happened at {@code millis}. */
        public TurnEnd at(final long millis) {
            return new TurnEnd(costUsd, durationMillis, numTurns, error, text, spanMillis, millis);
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
