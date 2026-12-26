package dev.marregui.comando.testkit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Writes a shell script that stands in for {@code claude -p}: it reads the prompts line by line and answers each with
 * the steps given for it, until its input ends. A control request is answered with success. A step is a line of shell,
 * made by {@link #say} and the methods beside it; the texts and JSON passed to them are written as they are, so they
 * hold no single quote but those of {@link #COUNT} and {@link #firstThen}.
 */
public final class FakeClaude {

    /** In a text or in JSON: how many prompts this one's rule has answered, itself included. */
    public static final String COUNT = "'$n'";

    private static final String CONTROL_SUCCESS =
            "{\"type\":\"control_response\",\"response\":{\"subtype\":\"success\",\"request_id\":\"x\"}}";
    private static final String RESULT =
            "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"";
    private static final String ONE_TURN = "\",\"total_cost_usd\":0,\"duration_ms\":1,\"num_turns\":1,";

    private final Path script;
    private final List<String> arms = new ArrayList<>();
    private String keep = "";
    private int rules;

    private FakeClaude(final Path script) {
        this.script = script;
    }

    /** A stand-in to be written to the file {@code script}. */
    public static FakeClaude at(final Path script) {
        return new FakeClaude(script);
    }

    /** Writes one line of JSON to the output. */
    public static String say(final String json) {
        return "printf '%s\\n' '" + json + '\'';
    }

    /** Waits until {@code file} exists. */
    public static String waitFor(final Path file) {
        return "while [ ! -f '" + file + "' ]; do sleep 0.05; done";
    }

    /** {@code steps}, from the second prompt of the rule on. */
    public static String fromTheSecond(final String... steps) {
        return "if [ \"$n\" -gt 1 ]; then " + String.join("; ", steps) + "; fi";
    }

    /** In JSON: {@code first} for the rule's first prompt, {@code then} for every later one. */
    public static String firstThen(final int first, final int then) {
        return "'$([ \"$n\" -eq 1 ] && echo " + first + " || echo " + then + ")'";
    }

    /** The turn's first line: the conversation it is in. */
    public static String init(final String conversation) {
        return say("{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"" + conversation
                + "\",\"model\":\"fake\",\"cwd\":\"/tmp\",\"claude_code_version\":\"0.0.1\","
                + "\"permissionMode\":\"default\",\"capabilities\":[]}");
    }

    /** An answer of one text, {@code text} as JSON writes it, in a context of 10 tokens. */
    public static String text(final String messageId, final String text) {
        return text(messageId, text, "10");
    }

    /** An answer of one text, in a context of {@code tokens}, a number or {@link #firstThen}. */
    public static String text(final String messageId, final String text, final String tokens) {
        return say("{\"type\":\"assistant\",\"parent_tool_use_id\":null,\"message\":{\"id\":\"" + messageId
                + "\",\"content\":[{\"type\":\"text\",\"text\":\"" + text + "\"}],\"usage\":{\"input_tokens\":"
                + tokens + "}}}");
    }

    /** The end of a turn that succeeded, in a context of 10 tokens. */
    public static String result(final String text) {
        return say(RESULT + text + ONE_TURN + "\"usage\":{\"input_tokens\":10}}");
    }

    /** The end of a turn that succeeded, in a context of {@code tokens} of a window of {@code window}. */
    public static String result(final String text, final String tokens, final int window) {
        return say(RESULT + text + ONE_TURN + "\"usage\":{\"input_tokens\":" + tokens
                + "},\"modelUsage\":{\"fake\":{\"contextWindow\":" + window + "}}}");
    }

    /** The end of a command that ran no turn, as {@code /compact} and {@code /clear} do. */
    public static String commandResult() {
        return say(RESULT + "\",\"total_cost_usd\":0,\"duration_ms\":1,\"num_turns\":0}");
    }

    /** What {@code /compact} reports in {@code conversation}, its result included. */
    public static String compaction(final String conversation, final int before, final int after) {
        return String.join("\n      ",
                say("{\"type\":\"system\",\"subtype\":\"status\",\"status\":\"compacting\"}"),
                say("{\"type\":\"system\",\"subtype\":\"status\",\"status\":null,\"compact_result\":\"success\"}"),
                init(conversation),
                say("{\"type\":\"system\",\"subtype\":\"compact_boundary\",\"compact_metadata\":{"
                        + "\"trigger\":\"manual\",\"pre_tokens\":" + before + ",\"post_tokens\":" + after + "}}"),
                commandResult());
    }

    /** Appends every line the stand-in receives to {@code file}. */
    public FakeClaude keepingInput(final Path file) {
        keep = "  printf '%s\\n' \"$line\" >> '" + file + "'\n";
        return this;
    }

    /** The steps that answer an interrupt, after the success every control request gets. */
    public FakeClaude onInterrupt(final String... steps) {
        final List<String> all = new ArrayList<>(List.of(steps));
        all.addFirst(say(CONTROL_SUCCESS));
        return on("'\"subtype\":\"interrupt\"'", all);
    }

    /** The steps that answer the prompt {@code text}; rules are tried in the order they were added. */
    public FakeClaude onPrompt(final String text, final String... steps) {
        return on("'\"content\":\"" + text + "\"'", List.of(steps));
    }

    /** The steps that answer every prompt no earlier rule took. */
    public FakeClaude onAnyPrompt(final String... steps) {
        return on("'\"type\":\"user\"'", List.of(steps));
    }

    /** Writes the script and returns its path, as the configuration takes it. */
    public Path write() throws IOException {
        Files.writeString(script, "#!/bin/sh\nwhile IFS= read -r line; do\n" + keep + "  case \"$line\" in\n"
                + String.join("", arms)
                + "    *'\"control_request\"'*)\n      " + say(CONTROL_SUCCESS) + " ;;\n"
                + "  esac\ndone\n");
        if (!script.toFile().setExecutable(true)) {
            throw new IOException("not made executable [file=" + script + ']');
        }
        return script;
    }

    private FakeClaude on(final String pattern, final List<String> steps) {
        final String counter = "n" + ++rules;
        arms.add("    *" + pattern + "*)\n      " + counter + "=$((" + counter + "+1)); n=$" + counter + "\n      "
                + String.join("\n      ", steps) + "\n      ;;\n");
        return this;
    }
}
