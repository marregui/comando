package dev.marregui.comando.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// [TestReports] reads the JUnit XML a build wrote into a tree labelled with its totals.
/// - A report that cannot be read is counted in the label, and none that can be read never reads as tests that passed.
/// - No report at all is no tree.
class TestReportsTest {

    private static final String PASSED = """
            <testsuite name="dev.x.PassedTest" tests="1" skipped="0" failures="0" errors="0" time="0.1">
              <testcase name="opens()" classname="dev.x.PassedTest" time="0.1"/>
            </testsuite>
            """;

    @TempDir
    Path root;
    private Path results;

    @BeforeEach
    void makeResultsFolder() throws IOException {
        results = Files.createDirectories(root.resolve("db/build/test-results/test"));
    }

    /// A report cut off in the middle beside one that passed: the label gives the test that passed and the report that
    /// could not be read.
    @Test
    void anUnreadableReportIsCountedInTheLabel() throws IOException {
        Files.writeString(results.resolve("TEST-dev.x.PassedTest.xml"), PASSED);
        Files.writeString(results.resolve("TEST-dev.x.CutTest.xml"), "<testsuite name=\"dev.x.CutTest\" tests=");
        assertThat(TestReports.collect(root, 0).tree().label()).isEqualTo("1 tests passed, 1 report unreadable");
    }

    /// When no report can be read the label says only that, not that 0 tests passed.
    @Test
    void whenNoReportCanBeReadTheLabelClaimsNoTests() throws IOException {
        Files.writeString(results.resolve("TEST-dev.x.OneTest.xml"), "");
        Files.writeString(results.resolve("TEST-dev.x.TwoTest.xml"), "<testsuite>");
        assertThat(TestReports.collect(root, 0).tree().label()).isEqualTo("2 reports unreadable");
    }

    /// Reports that can all be read are labelled with their totals alone.
    @Test
    void readableReportsAreLabelledWithTheirTotals() throws IOException {
        Files.writeString(results.resolve("TEST-dev.x.PassedTest.xml"), PASSED);
        assertThat(TestReports.collect(root, 0).tree().label()).isEqualTo("1 tests passed");
    }

    /// A build that wrote no report gives no tree.
    @Test
    void noReportIsNoTree() {
        assertThat(TestReports.collect(root, 0)).isSameAs(TestReports.NONE);
    }
}
