package dev.marregui.comando.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/// The CI's test report, `ci/TestReport.java`, run as the workflow runs it on a build made here.
/// - It fails when a module with tests left no results, or when a result cannot be read, and names which.
/// - Given a shard's list, it fails when a class of the list left no result of the shard's task, or without the list.
/// - Skipped tests are named and do not fail it; results of `uiTest` alone expect no other module.
class CiTestReportTest {

    /// The most a run may take: it compiles one source file, about 1 s here, on a loaded CI runner.
    private static final long RUN_SECONDS = 60;
    private static final String PASSED = suite("<testcase name=\"a()\" classname=\"x.T\"/>", 0);

    @TempDir
    Path root;

    /// `one` and `two` have tests, `bare` has none.
    @BeforeEach
    void makeBuild() throws IOException {
        Files.writeString(root.resolve("settings.gradle.kts"),
                "rootProject.name = \"x\"\n\ninclude(\"one\", \"two\", \"bare\")\n");
        Files.createDirectories(root.resolve("one/src/test/java"));
        Files.createDirectories(root.resolve("two/src/test/java"));
        Files.createDirectories(root.resolve("bare/src/main/java"));
    }

    /// Every module with tests has results: the run passes, and names the test that was skipped.
    @Test
    void aCompleteBuildPassesAndNamesItsSkippedTests() throws Exception {
        result("one", "test", PASSED);
        result("two", "test", suite("<testcase name=\"b()\" classname=\"x.U\"><skipped/></testcase>", 1));
        final Run run = report();
        assertThat(run.out()).contains("| one | 1 | 0 | 0 | 0 |", "| two | 1 | 1 | 0 | 0 |", "- `x.U > b()`")
                .doesNotContain("Unreadable", "No results", "bare");
        assertThat(run.exit()).isZero();
    }

    /// A module whose tests left no results fails the run and is named.
    @Test
    void aModuleWithoutResultsFailsTheRun() throws Exception {
        result("one", "test", PASSED);
        final Run run = report();
        assertThat(run.out()).contains("No results", "- `two`").doesNotContain("bare");
        assertThat(run.exit()).isEqualTo(1);
    }

    /// A result that was cut off, and one that is no text, fail the run and are named; the others are still counted.
    @Test
    void anUnreadableResultFailsTheRun() throws Exception {
        result("one", "test", PASSED);
        result("two", "test", PASSED.substring(0, PASSED.length() - 20));
        Files.write(root.resolve("two/build/test-results/test/TEST-x.Bytes.xml"), new byte[]{(byte) 0xff, 0});
        final Run run = report();
        assertThat(run.out()).contains("| one | 1 |", "Unreadable", "two/build/test-results/test/TEST-x.T.xml",
                "two/build/test-results/test/TEST-x.Bytes.xml").doesNotContain("No results");
        assertThat(run.exit()).isEqualTo(1);
    }

    /// Results of `uiTest` alone pass without the other modules.
    @Test
    void aWindowRunExpectsNoOtherModule() throws Exception {
        result("two", "uiTest", PASSED);
        final Run run = report();
        assertThat(run.out()).contains("| two (uiTest) | 1 |").doesNotContain("No results");
        assertThat(run.exit()).isZero();
    }

    /// A job passes when every class of its shard has a result, whichever modules ran none.
    @ParameterizedTest
    @ValueSource(strings = {"test", "uiTest"})
    void aCompleteShardPasses(final String task) throws Exception {
        result("one", task, PASSED);
        Files.writeString(root.resolve("shard.txt"), "one/x/T");
        final Run run = report(task, "shard.txt");
        assertThat(run.out()).contains("| 1 | 0 | 0 | 0 |").doesNotContain("No results", "not written");
        assertThat(run.exit()).isZero();
    }

    /// A class of the shard without a result of the shard's task fails the run and is named, also when the other task
    /// left a result of that class.
    @ParameterizedTest
    @CsvSource({"test, uiTest", "uiTest, test"})
    void aClassOfTheShardWithoutResultsFailsTheRun(final String task, final String other) throws Exception {
        result("one", task, PASSED);
        result("two", other, PASSED);
        Files.writeString(root.resolve("shard.txt"), "one/x/T\none/x/y/Gone\ntwo/x/T");
        final Run run = report(task, "shard.txt");
        assertThat(run.out()).contains("No results from these classes", "- `one/x/y/Gone`", "- `two/x/T`")
                .doesNotContain("- `one/x/T`");
        assertThat(run.exit()).isEqualTo(1);
    }

    /// Without the shard's list, which a build that stopped early did not write, the run still reports, and fails.
    @Test
    void aShardWithoutItsListIsReportedAndFails() throws Exception {
        result("one", "test", PASSED);
        final Run run = report("test", "shard.txt");
        assertThat(run.out()).contains("| one | 1 | 0 | 0 | 0 |", "`shard.txt`, was not written")
                .doesNotContain("Exception");
        assertThat(run.exit()).isEqualTo(1);
    }

    private static String suite(final String testcase, final int skipped) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<testsuite name=\"x.T\" tests=\"1\" skipped=\""
                + skipped + "\" failures=\"0\" errors=\"0\" time=\"0.1\">\n  " + testcase + "\n</testsuite>\n";
    }

    private void result(final String module, final String task, final String xml) throws IOException {
        final Path dir = Files.createDirectories(root.resolve(module + "/build/test-results/" + task));
        Files.writeString(dir.resolve("TEST-x.T.xml"), xml);
    }

    private Run report(final String... args) throws Exception {
        final Path out = root.resolve("out.txt");
        final List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                Path.of("..", "ci", "TestReport.java").toRealPath().toString()));
        command.addAll(List.of(args));
        final ProcessBuilder java = new ProcessBuilder(command)
                .directory(root.toFile()).redirectErrorStream(true).redirectOutput(out.toFile());
        // on CI the job's own summary must not get this build's table
        java.environment().remove("GITHUB_STEP_SUMMARY");
        final Process p = java.start();
        try {
            assertThat(p.waitFor(RUN_SECONDS, TimeUnit.SECONDS)).as("the report ended").isTrue();
        } finally {
            p.destroyForcibly();
        }
        return new Run(p.exitValue(), Files.readString(out));
    }

    /// A run's exit code and what it printed.
    private record Run(int exit, String out) {
    }
}
