package dev.marregui.comando.testkit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// [FakeClaude] writes a script a shell runs, which answers its input as the rules given say.
class FakeClaudeTest {

    private static final String CONTROL = "{\"type\":\"control_request\",\"request\":{\"subtype\":\"initialize\"}}";
    private static final String INTERRUPT = "{\"type\":\"control_request\",\"request\":{\"subtype\":\"interrupt\"}}";

    @TempDir
    Path home;

    /// Each prompt is answered by the first rule that takes it, with that rule's own count; a control request with
    /// success, an interrupt with success and its steps; what was received is kept, in order.
    @Test
    void eachPromptIsAnsweredByItsOwnRule() throws Exception {
        final Path kept = home.resolve("kept");
        final Path script = FakeClaude.at(home.resolve("fake")).keepingInput(kept)
                .onInterrupt(FakeClaude.say("interrupted"))
                .onPrompt("/reflect", FakeClaude.say("r" + FakeClaude.COUNT),
                        FakeClaude.fromTheSecond(FakeClaude.waitFor(kept), FakeClaude.say("later")))
                .onAnyPrompt(FakeClaude.say("m" + FakeClaude.COUNT + " " + FakeClaude.firstThen(50, 10)))
                .write();
        final List<String> input = List.of(CONTROL, user("a"), user("/reflect"), INTERRUPT, user("/reflect"),
                user("b"));

        final List<String> output = run(script, input);

        assertThat(output).hasSize(8);
        assertThat(output.get(0)).contains("control_response");
        assertThat(output.get(3)).contains("control_response");
        assertThat(output).filteredOn(l -> !l.contains("control_response"))
                .containsExactly("m1 50", "r1", "interrupted", "r2", "later", "m2 10");
        assertThat(Files.readAllLines(kept)).isEqualTo(input);
    }

    /// The lines of a turn and of a compaction are written one a line, a `\n` in a text left as JSON writes it.
    @Test
    void aTurnAndACompactionAreOneJsonLineEach() throws Exception {
        final Path script = FakeClaude.at(home.resolve("fake"))
                .onPrompt("/compact", FakeClaude.compaction("c-1", 30, 5))
                .onAnyPrompt(FakeClaude.init("c-1"), FakeClaude.text("m" + FakeClaude.COUNT, "a\\nb"),
                        FakeClaude.result("a\\nb", "7", 100))
                .write();

        final List<String> output = run(script, List.of(user("go"), user("/compact")));

        assertThat(output).hasSize(8).allMatch(l -> l.startsWith("{") && l.endsWith("}"));
        assertThat(output.get(1)).contains("\"id\":\"m1\"", "\"text\":\"a\\nb\"", "\"input_tokens\":10");
        assertThat(output.get(2)).contains("\"input_tokens\":7", "\"contextWindow\":100");
        assertThat(output.get(6)).contains("\"pre_tokens\":30", "\"post_tokens\":5");
    }

    private static String user(final String text) {
        return "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":\"" + text + "\"}}";
    }

    /// What the script writes for `input`; its input ends there, so the script does too.
    private List<String> run(final Path script, final List<String> input) throws Exception {
        final Path in = Files.write(home.resolve("in"), input);
        final Path out = home.resolve("out");
        final Process process = new ProcessBuilder(script.toString()).redirectInput(in.toFile())
                .redirectOutput(out.toFile()).redirectError(home.resolve("err").toFile()).start();
        try {
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).as("the script ended").isTrue();
        } finally {
            process.destroyForcibly();
        }
        assertThat(process.exitValue()).as("%s", Files.readString(home.resolve("err"))).isZero();
        return Files.readAllLines(out);
    }
}
