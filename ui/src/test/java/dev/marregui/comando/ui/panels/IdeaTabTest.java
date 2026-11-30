package dev.marregui.comando.ui.panels;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// The IntelliJ tab's rows: a window a session opened has a row while IntelliJ lists it open, and none once it closes.
class IdeaTabTest {

    /// A recorded project IntelliJ lists as open is a row, named by its `.idea/.name`; one it does not list has none,
    /// and its record goes once it is older than the opening grace; a project nobody recorded has no row.
    @Test
    void aRowLivesWhileTheWindowASessionOpenedIsOpen(@TempDir final Path dir) throws Exception {
        final Path openings = Files.createDirectories(dir.resolve("openings"));
        final Path open = Files.createDirectories(dir.resolve("open"));
        Files.createDirectories(open.resolve(".idea"));
        Files.writeString(open.resolve(".idea/.name"), "zulu · repo\n", StandardCharsets.UTF_8);
        final Path closed = Files.createDirectories(dir.resolve("closed"));
        final Path stranger = Files.createDirectories(dir.resolve("stranger"));
        IdeaTab.record(openings, open);
        IdeaTab.record(openings, closed);
        final Path recent = dir.resolve("recentProjects.xml");
        Files.writeString(recent, "<application><component name=\"RecentProjectsManager\">"
                + "<option name=\"additionalInfo\"><map>"
                + entry(open, true) + entry(closed, false) + entry(stranger, true)
                + "</map></option></component></application>", StandardCharsets.UTF_8);

        assertThat(IdeaTab.read(openings, recent)).containsExactly(new IdeaTab.Project(open, "zulu · repo"));
        assertThat(openings.toFile().list()).as("a closed window's record waits out the grace").hasSize(2);

        try (var files = Files.list(openings)) {
            for (final Path f : files.toList()) {
                Files.setLastModifiedTime(f, FileTime.from(Instant.now().minus(12, ChronoUnit.MINUTES)));
            }
        }
        assertThat(IdeaTab.read(openings, recent)).containsExactly(new IdeaTab.Project(open, "zulu · repo"));
        assertThat(openings.toFile().list()).as("the closed window's record is gone, the open one's kept").hasSize(1);
    }

    /// A project without `.idea/.name` is named by its folder.
    @Test
    void aProjectWithoutANameFileIsNamedByItsFolder(@TempDir final Path dir) {
        assertThat(IdeaTab.name(dir.resolve("hivemq-edge2"))).isEqualTo("hivemq-edge2");
    }

    /// A row's branch comes from the project's `.git/HEAD`: the branch's name, or a detached commit's first 9 digits.
    @Test
    void theBranchIsReadFromHead(@TempDir final Path dir) throws Exception {
        final Path git = Files.createDirectories(dir.resolve(".git"));
        Files.writeString(git.resolve("HEAD"), "ref: refs/heads/feature/EDG-1261/unshared-tyne-bridge\n",
                StandardCharsets.UTF_8);
        assertThat(IdeaTab.branch(dir)).isEqualTo("feature/EDG-1261/unshared-tyne-bridge");
        Files.writeString(git.resolve("HEAD"), "0123456789abcdef\n", StandardCharsets.UTF_8);
        assertThat(IdeaTab.branch(dir)).isEqualTo("012345678");
        assertThat(IdeaTab.branch(dir.resolve("missing"))).isEmpty();
    }

    private static String entry(final Path root, final boolean opened) {
        return "<entry key=\"" + root + "\"><value><RecentProjectMetaInfo opened=\"" + opened + "\"/></value></entry>";
    }
}
