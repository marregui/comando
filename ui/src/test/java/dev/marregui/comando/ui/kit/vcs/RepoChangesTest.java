package dev.marregui.comando.ui.kit.vcs;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.model.RepoStatus;

import static org.assertj.core.api.Assertions.assertThat;

/// [RepoChanges] holds the repositories' changed files for the file tree to mark.
/// - A changed file is found by its normalised path, and every folder holding one inside the repository.
/// - Listeners hear only of a read that changed something, until stopped.
class RepoChangesTest {

    private static RepoStatus repo(final RepoStatus.FileChange... changes) {
        return new RepoStatus("/r", "main", List.of(changes), false, "");
    }

    /// [RepoChanges#of] gives a file's kind for its path with `..` or nothing for an unchanged file;
    /// [RepoChanges#holdsChanges] is true for each ancestor folder inside the repository and false for a clean folder
    /// or one above the repository.
    @Test
    void filesAndTheFoldersHoldingThemAreFoundByPath() {
        final RepoChanges c = new RepoChanges();
        c.set(List.of(repo(new RepoStatus.FileChange("src/main/A.java", "", RepoStatus.Kind.MODIFIED),
                new RepoStatus.FileChange("notes/n.md", "", RepoStatus.Kind.UNTRACKED))));
        assertThat(c.of(Path.of("/r/src/main/A.java"))).contains(RepoStatus.Kind.MODIFIED);
        assertThat(c.of(Path.of("/r/src/main/../main/A.java"))).as("normalized").contains(RepoStatus.Kind.MODIFIED);
        assertThat(c.of(Path.of("/r/src/main/B.java"))).isEmpty();
        assertThat(c.holdsChanges(Path.of("/r/src"))).isTrue();
        assertThat(c.holdsChanges(Path.of("/r/src/main"))).isTrue();
        assertThat(c.holdsChanges(Path.of("/r/notes"))).isTrue();
        assertThat(c.holdsChanges(Path.of("/r/docs"))).isFalse();
        assertThat(c.holdsChanges(Path.of("/"))).as("above the repository: not its business").isFalse();
    }

    /// git lists a folder it does not track as one `notes/` entry: [RepoChanges#of] gives untracked for the folder and
    /// for anything at any depth inside it, [RepoChanges#holdsChanges] is true for the folder and its subfolders, and a
    /// sibling whose name starts the same (`notes2`) stays clean.
    @Test
    void everythingInsideAnUntrackedFolderIsUntracked() {
        final RepoChanges c = new RepoChanges();
        c.set(List.of(repo(new RepoStatus.FileChange("notes/", "", RepoStatus.Kind.UNTRACKED))));
        assertThat(c.of(Path.of("/r/notes"))).contains(RepoStatus.Kind.UNTRACKED);
        assertThat(c.of(Path.of("/r/notes/deep/n.md"))).contains(RepoStatus.Kind.UNTRACKED);
        assertThat(c.of(Path.of("/r/notes2/n.md"))).isEmpty();
        assertThat(c.holdsChanges(Path.of("/r/notes/deep"))).isTrue();
        assertThat(c.holdsChanges(Path.of("/r/notes2"))).isFalse();
    }

    /// A folder inside an untracked folder has that folder's entry as its changes, so the Changes view it opens is
    /// not empty; a sibling does not.
    @Test
    void aFolderInsideAnUntrackedFolderHasItsEntryAsChanges() {
        final RepoStatus r = repo(new RepoStatus.FileChange("notes/", "", RepoStatus.Kind.UNTRACKED));
        assertThat(RepoChanges.changesIn(r, "notes/deep")).extracting(RepoStatus.FileChange::path)
                .containsExactly("notes/");
        assertThat(RepoChanges.changesIn(r, "notes")).extracting(RepoStatus.FileChange::path)
                .containsExactly("notes/");
        assertThat(RepoChanges.changesIn(r, "notes2")).isEmpty();
    }

    /// A watched repository inside a folder the outer one does not track answers for its own files: a clean file of
    /// it is not untracked.
    @Test
    void aNestedRepositoryAnswersForItsOwnFiles() {
        final RepoChanges c = new RepoChanges();
        c.set(List.of(repo(new RepoStatus.FileChange("inner/", "", RepoStatus.Kind.UNTRACKED)),
                new RepoStatus("/r/inner", "main", List.of(), false, "")));
        assertThat(c.of(Path.of("/r/inner/src/A.java"))).isEmpty();
        assertThat(c.holdsChanges(Path.of("/r/inner/src"))).isFalse();
    }

    /// Setting an equal status twice is heard once; after stop an empty set is not heard and leaves no repositories.
    @Test
    void listenersHearOnlyOfAReadThatChangedSomething() {
        final RepoChanges c = new RepoChanges();
        final AtomicInteger heard = new AtomicInteger();
        final Runnable stop = c.listen(heard::incrementAndGet);
        final RepoStatus r = repo(new RepoStatus.FileChange("a", "", RepoStatus.Kind.ADDED));
        c.set(List.of(r));
        c.set(List.of(repo(new RepoStatus.FileChange("a", "", RepoStatus.Kind.ADDED))));
        assertThat(heard).hasValue(1);
        stop.run();
        c.set(List.of());
        assertThat(heard).hasValue(1);
        assertThat(c.repos()).isEmpty();
    }
}
