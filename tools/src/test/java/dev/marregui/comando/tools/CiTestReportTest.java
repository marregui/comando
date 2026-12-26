package dev.marregui.comando.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// The CI's test report, `ci/TestReport.java`, run as the workflow runs it on a build made here.
/// - It fails when a module with tests left no results, or when a result cannot be read, and names which.
/// - Skipped tests are named and do not fail it; the window job, which runs one task of one module, expects no other.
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

    /// The window job has results of `uiTest` alone, and passes without the other modules.
    @Test
    void theWindowJobExpectsNoOtherModule() throws Exception {
        result("two", "uiTest", PASSED);
        final Run run = report();
        assertThat(run.out()).contains("| two (uiTest) | 1 |").doesNotContain("No results");
        assertThat(run.exit()).isZero();
    }

    private static String suite(final String testcase, final int skipped) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<testsuite name=\"x.T\" tests=\"1\" skipped=\""
                + skipped + "\" failures=\"0\" errors=\"0\" time=\"0.1\">\n  " + testcase + "\n</testsuite>\n";
    }

    private void result(final String module, final String task, final String xml) throws IOException {
        final Path dir = Files.createDirectories(root.resolve(module + "/build/test-results/" + task));
        Files.writeString(dir.resolve("TEST-x.T.xml"), xml);
    }

    private Run report() throws Exception {
        final Path out = root.resolve("out.txt");
        final ProcessBuilder java = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                Path.of("..", "ci", "TestReport.java").toRealPath().toString())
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
