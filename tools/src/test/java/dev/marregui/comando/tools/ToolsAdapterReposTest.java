package dev.marregui.comando.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.console.ConsoleRegistry;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;

/// [ToolsAdapter] watches folders and git repositories and reads, sends, rolls back and removes changes in them.
/// - The Changes view's repositories are read at once, every kind of change listed.
/// - The poll leaves a slow repository alone for ten times as long as its last read took; a forced read does not wait.
/// - A watched folder in a repository leaves out what git ignores, and brings its repository's status for the colours.
/// - A watched folder opens before its repository's status is read, and is sent again once git says what it ignores;
///   so is a folder read whole, and one closed again before the status ends.
/// - A folder that is a repository's top is read beside the repository that ignores it.
/// - A folder git ignores as a whole shows all it holds; a folder outside any repository is read whole.
/// - A change is read with its before and after texts.
/// - Rolling back takes every kind of change to `HEAD` and keeps what it replaced in the Trash; without a Trash nothing
///   is lost.
/// - Removing sends files to the Trash and takes a new file out of the index.
/// - A repository write asked for before close finishes before close returns.
class ToolsAdapterReposTest {

    private static final Duration WAIT = Duration.ofSeconds(20);

    private final RecordingSink sink = new RecordingSink();

    /// Watching a folder inside a test repository with changes sends one ReposLoaded for the repository's top, listing
    /// the added, deleted, renamed and modified files and the untracked folder in path order.
    @Test
    void theChangesViewsRepositoriesAreReadAtOnce(@TempDir final Path dir) throws Exception {
        final Path root = GitTest.repo(dir.toRealPath());
        try (final ToolsAdapter tools = adapter()) {
            tools.watchRepos(List.of(folder("src", root.resolve("src"))), true);
            final Intent.ReposLoaded loaded = sink.await(Intent.ReposLoaded.class, r -> !r.repos().isEmpty(), WAIT);
            final RepoStatus s = loaded.repos().getFirst();
            assertThat(s.root()).isEqualTo(root.toString());
            assertThat(s.changes()).extracting(RepoStatus.FileChange::path)
                    .containsExactly("added.txt", "gone.txt", "new name.txt", "notes/", "src/main/A.java");
        }
    }

    /// The tree of a watched repository folder, once its repository's status is read, holds its tracked and untracked
    /// entries but not the ignored `dist`, and the repository's status follows for the folder tabs' colours.
    @Test
    void aWatchedFolderInARepositoryLeavesOutWhatGitIgnores(@TempDir final Path dir) throws Exception {
        final Path root = GitTest.repo(dir.toRealPath());
        final FolderRoot f = folder("repo", root);
        try (final ToolsAdapter tools = adapter()) {
            tools.watchFolders(List.of(f));
            final Intent.FolderLoaded loaded =
                    sink.await(Intent.FolderLoaded.class, l -> !labels(l).contains("dist"), WAIT);
            assertThat(labels(loaded)).contains("src", "notes", "added.txt");
            // the open folder's repository comes with it, for the tab's colours
            final Intent.ReposLoaded repos = sink.await(Intent.ReposLoaded.class, r -> !r.repos().isEmpty(), WAIT);
            assertThat(repos.repos()).extracting(RepoStatus::root).containsExactly(root.toString());
        }
    }

    /// With a git that answers `status` only once the test lets it, the watched folder's tree arrives while the status
    /// is still being read, the ignored `dist` in it as nothing is known of the repository yet; once the status ends
    /// the tree is sent again without `dist`.
    @Test
    void aWatchedFolderOpensBeforeItsRepositorysStatusIsRead(@TempDir final Path dir) throws Exception {
        final Path root = GitTest.repo(Files.createDirectories(dir.resolve("repo")).toRealPath());
        final Path go = dir.resolve("go");
        try (final ToolsAdapter tools = adapter(gatedGit(dir, go))) {
            tools.watchFolders(List.of(folder("repo", root)));
            // well inside the time after which a status that does not end is given up
            final Intent.FolderLoaded first =
                    sink.await(Intent.FolderLoaded.class, Duration.ofMillis(Git.TIMEOUT_MILLIS / 2));
            assertThat(labels(first)).contains("src", "notes", "added.txt", "dist");
            assertThat(sink.of(Intent.ReposLoaded.class)).as("the status is still being read").isEmpty();

            Files.createFile(go);

            final Intent.FolderLoaded second =
                    sink.await(Intent.FolderLoaded.class, l -> !labels(l).contains("dist"), WAIT);
            assertThat(labels(second)).contains("src", "notes", "added.txt");
            sink.await(Intent.ReposLoaded.class, r -> !r.repos().isEmpty(), WAIT);
        }
        // the adapter closed: nothing more is sent
        assertThat(labels(sink.of(Intent.FolderLoaded.class).getLast())).as("the last tree").doesNotContain("dist");
    }

    /// A folder opened and closed again while the status is held back still gets its tree without the ignored `dist`
    /// once the status ends: the filter searches the trees of closed folders.
    @Test
    void aFolderClosedBeforeTheStatusEndsGetsItsTreeWithoutWhatGitIgnores(@TempDir final Path dir) throws Exception {
        final Path root = GitTest.repo(Files.createDirectories(dir.resolve("repo")).toRealPath());
        final Path go = dir.resolve("go");
        try (final ToolsAdapter tools = adapter(gatedGit(dir, go))) {
            tools.watchFolders(List.of(folder("repo", root)));
            final Intent.FolderLoaded first =
                    sink.await(Intent.FolderLoaded.class, Duration.ofMillis(Git.TIMEOUT_MILLIS / 2));
            assertThat(labels(first)).contains("src", "dist");
            tools.watchFolders(List.of());

            Files.createFile(go);

            sink.await(Intent.FolderLoaded.class, l -> !labels(l).contains("dist"), WAIT);
        }
        assertThat(labels(sink.of(Intent.FolderLoaded.class).getLast())).as("the last tree").doesNotContain("dist");
    }

    /// The same for a folder read whole, as the filter reads a closed one: with the status held back its tree arrives
    /// with the ignored `dist`, and once the status ends it is sent again without it.
    @Test
    void aFolderReadWholeIsSentBeforeItsRepositorysStatusIsRead(@TempDir final Path dir) throws Exception {
        final Path root = GitTest.repo(Files.createDirectories(dir.resolve("repo")).toRealPath());
        final Path go = dir.resolve("go");
        try (final ToolsAdapter tools = adapter(gatedGit(dir, go))) {
            tools.readFolders(List.of(folder("repo", root)));
            final Intent.FolderLoaded first =
                    sink.await(Intent.FolderLoaded.class, Duration.ofMillis(Git.TIMEOUT_MILLIS / 2));
            assertThat(labels(first)).contains("src", "dist");

            Files.createFile(go);

            sink.await(Intent.FolderLoaded.class, l -> !labels(l).contains("dist"), WAIT);
        }
        assertThat(labels(sink.of(Intent.FolderLoaded.class).getLast())).as("the last tree").doesNotContain("dist");
    }

    /// With a git whose status takes 0.5 s and leaves one more untracked file each run, the poll every 20 ms reads the
    /// repository once, then not again for ten times as long as that read took; a forced read (the Changes view
    /// watching again) still reads at once, and the poll reads again once the back-off has passed.
    @Test
    void aSlowRepositoryIsNotReadAgainByThePollUntilItsBackOffHasPassed(@TempDir final Path dir) throws Exception {
        final Path root = GitTest.repo(Files.createDirectories(dir.resolve("repo")).toRealPath());
        final Path log = dir.resolve("status.log");
        final Path fake = dir.resolve("slow-git.sh");
        Files.writeString(fake, """
                #!/bin/sh
                case "$*" in
                  *status*) echo x >> '%1$s'; n=$(wc -l < '%1$s' | tr -d ' '); touch '%2$s/u'$n; sleep 0.5 ;;
                esac
                exec git "$@"
                """.formatted(log, root));
        assertThat(fake.toFile().setExecutable(true)).isTrue();
        final List<FolderRoot> folders = List.of(folder("repo", root));
        try (final ToolsAdapter tools = adapter(new Git(fake.toString()))) {
            tools.watchRepos(folders, true);
            sink.await(Intent.ReposLoaded.class, r -> untracked(r).contains("u1"), WAIT);
            final long firstReadNanos = System.nanoTime();
            tools.pollFolders(Duration.ofMillis(20));
            // a fixed wait that checks nothing happens: without the back-off the poll runs status about three times
            Thread.sleep(1_500);
            assertThat(Files.readAllLines(log)).as("status runs while backing off").hasSize(1);

            tools.watchRepos(folders, true);

            sink.await(Intent.ReposLoaded.class, r -> untracked(r).contains("u2"), WAIT);
            assertThat(System.nanoTime() - firstReadNanos).as("the forced read came inside the back-off")
                    .isLessThan(Duration.ofSeconds(5).toNanos());
            sink.await(Intent.ReposLoaded.class, r -> untracked(r).contains("u3"), WAIT);
        }
    }

    /// A nested repository (the brain inside the kit, ignored by the kit) is read as a repository of its own, each
    /// listing only its own changes.
    @Test
    void aFolderThatIsARepositorysTopIsReadBesideTheRepositoryItIgnoresInside(@TempDir final Path dir)
            throws Exception {
        final Path kit = dir.toRealPath();
        GitTest.git(kit, "init", "-q");
        Files.writeString(kit.resolve(".gitignore"), "BRAIN/\n");
        Files.createDirectories(kit.resolve("hooks"));
        Files.writeString(kit.resolve("hooks/guard.py"), "a = 1\n");
        GitTest.git(kit, "add", "-A");
        GitTest.git(kit, "commit", "-q", "-m", "kit");
        final Path brain = Files.createDirectories(kit.resolve("BRAIN"));
        GitTest.git(brain, "init", "-q");
        Files.createDirectories(brain.resolve("MEMORY"));
        Files.writeString(brain.resolve("MEMORY/m.md"), "m\n");
        GitTest.git(brain, "add", "-A");
        GitTest.git(brain, "commit", "-q", "-m", "brain");
        Files.writeString(kit.resolve("hooks/guard.py"), "a = 2\n");
        Files.writeString(brain.resolve("MEMORY/m.md"), "n\n");
        try (final ToolsAdapter tools = adapter()) {
            tools.watchRepos(List.of(new FolderRoot("Kit", kit.toString(), "", List.of("BRAIN", ".git")),
                    folder("Memory", brain.resolve("MEMORY"))), true);
            final Intent.ReposLoaded loaded = sink.await(Intent.ReposLoaded.class, r -> r.repos().size() == 2, WAIT);
            assertThat(loaded.repos()).extracting(RepoStatus::root).containsExactly(kit.toString(), brain.toString());
            assertThat(loaded.repos().getFirst().changes()).extracting(RepoStatus.FileChange::path)
                    .containsExactly("hooks/guard.py");
            assertThat(loaded.repos().get(1).changes()).extracting(RepoStatus.FileChange::path)
                    .containsExactly("MEMORY/m.md");
        }
    }

    /// Reading a modified file's change answers the follow ask with the change and its `HEAD` and working-tree texts.
    @Test
    void aChangeIsReadAndSent(@TempDir final Path dir) throws Exception {
        final Path root = GitTest.repo(dir.toRealPath());
        try (final ToolsAdapter tools = adapter()) {
            final RepoStatus.FileChange c = new RepoStatus.FileChange("src/main/A.java", "", RepoStatus.Kind.MODIFIED);
            tools.readChange(root.toString(), c, ChangeAsk.FOLLOW);
            final Intent.ChangeRead read = sink.await(Intent.ChangeRead.class, WAIT);
            assertThat(read.ask()).isEqualTo(ChangeAsk.FOLLOW);
            assertThat(read.texts().change()).isEqualTo(c);
            assertThat(read.texts().before()).contains("x = 1");
            assertThat(read.texts().after()).contains("x = 2");
        }
    }

    /// Watching the ignored `dist` folder itself shows its files: ignore rules apply only from a repository folder
    /// above.
    @Test
    void aFolderGitIgnoresAsAWholeShowsAllItHolds(@TempDir final Path dir) throws Exception {
        final Path root = GitTest.repo(dir.toRealPath());
        try (final ToolsAdapter tools = adapter()) {
            tools.watchFolders(List.of(folder("dist", root.resolve("dist"))));
            final Intent.FolderLoaded loaded = sink.await(Intent.FolderLoaded.class, WAIT);
            assertThat(loaded.tree().children()).extracting(ViewSpec.TreeNode::label).containsExactly("bundle.js");
        }
    }

    /// A folder in no repository shows every entry, `dist` included, with no git filtering.
    @Test
    void aFolderOutsideAnyRepositoryIsReadAsBefore(@TempDir final Path dir) throws Exception {
        final Path plain = Files.createDirectories(dir.toRealPath().resolve("plain"));
        Files.createDirectories(plain.resolve("dist"));
        Files.writeString(plain.resolve("dist/x.txt"), "x");
        try (final ToolsAdapter tools = adapter()) {
            tools.watchFolders(List.of(folder("plain", plain)));
            final Intent.FolderLoaded loaded = sink.await(Intent.FolderLoaded.class, WAIT);
            assertThat(loaded.tree().children()).extracting(ViewSpec.TreeNode::label).containsExactly("dist");
        }
    }

    /// Rolling back modified, deleted, renamed, added and new files restores `HEAD`, leaves nothing to commit, says how
    /// many files went back, and moves the replaced versions to the Trash.
    @Test
    void rollingBackTakesEveryKindOfChangeToHeadAndKeepsWhatItReplacedInTheTrash(@TempDir final Path dir)
            throws Exception {
        final Path root = GitTest.repo(Files.createDirectories(dir.resolve("repo")).toRealPath());
        final List<Path> moved = new CopyOnWriteArrayList<>();
        List<RepoStatus.FileChange> all;
        try (final Git git = new Git()) {
            all = git.status(root).status().changes();
        }
        try (final ToolsAdapter tools = adapter(binIn(dir.resolve("bin"), moved))) {
            tools.rollBack(root.toString(), all);
            final Intent.Notify n = sink.await(Intent.Notify.class, WAIT);
            assertThat(n.text()).startsWith("Rolled back 5 files to HEAD; the versions you had are in the Trash");
        }
        try (final Git git = new Git()) {
            assertThat(git.status(root).status().changes()).as("nothing left to commit").isEmpty();
        }
        assertThat(Files.readString(root.resolve("src/main/A.java"))).contains("x = 1");
        assertThat(Files.readString(root.resolve("gone.txt"))).isEqualTo("bye\n");
        assertThat(Files.readString(root.resolve("old.txt"))).isEqualTo("same\n");
        assertThat(moved).extracting(p -> root.relativize(p).toString())
                .containsExactlyInAnyOrder("added.txt", "new name.txt", "notes/deep/n.md", "src/main/A.java");
    }

    /// Rolling back a folder git does not track moves the files it lists as untracked to the Trash and leaves the
    /// ignored ones inside it (`.env`) where they are.
    @Test
    void rollingBackAnUntrackedFolderKeepsItsIgnoredFiles(@TempDir final Path dir) throws Exception {
        final Path root = GitTest.repo(Files.createDirectories(dir.resolve("repo")).toRealPath());
        Files.createDirectories(root.resolve("tmp"));
        Files.writeString(root.resolve("tmp/.env"), "SECRET=1\n");
        Files.writeString(root.resolve("tmp/plan.md"), "# plan\n");
        Files.createDirectories(root.resolve(".git/info"));
        Files.writeString(root.resolve(".git/info/exclude"), ".env\n");
        final List<Path> moved = new CopyOnWriteArrayList<>();
        try (final ToolsAdapter tools = adapter(binIn(dir.resolve("bin"), moved))) {
            tools.rollBack(root.toString(), List.of(new RepoStatus.FileChange("tmp/", "", RepoStatus.Kind.UNTRACKED)));
            sink.await(Intent.Notify.class, WAIT);
        }
        assertThat(moved).extracting(p -> root.relativize(p).toString()).containsExactly("tmp/plan.md");
        assertThat(root.resolve("tmp/.env")).as("ignored: never listed, never trashed").exists();
        sink.clear();
        try (final ToolsAdapter tools = adapter(binIn(dir.resolve("bin"), moved))) {
            tools.rollBack(root.toString(), List.of(new RepoStatus.FileChange("tmp/", "", RepoStatus.Kind.UNTRACKED)));
            final Intent.Notify n = sink.await(Intent.Notify.class, WAIT);
            assertThat(n.text()).as("only the ignored file is left: nothing moved, and the notice says so")
                    .isEqualTo("Nothing rolled back; tmp: nothing untracked is left in it");
        }
    }

    /// On a desktop without a Trash the roll back is refused per file with a notice, and the modified file keeps its
    /// edit.
    @Test
    void withoutATrashAChangedFileStaysAsItIs(@TempDir final Path dir) throws Exception {
        final Path root = GitTest.repo(dir.toRealPath());
        try (final ToolsAdapter tools = adapter(ToolsAdapter.Trash.NONE)) {
            tools.rollBack(root.toString(),
                    List.of(new RepoStatus.FileChange("src/main/A.java", "", RepoStatus.Kind.MODIFIED)));
            final Intent.Notify n = sink.await(Intent.Notify.class, WAIT);
            assertThat(n.text()).isEqualTo("Nothing rolled back; A.java: this desktop has no Trash; left as it is");
        }
        assertThat(Files.readString(root.resolve("src/main/A.java"))).contains("x = 2");
    }

    /// Removing two files moves both to the Trash, says so, and takes a newly added file out of the index.
    @Test
    void removingSendsFilesToTheTrashAndANewOneOutOfTheIndex(@TempDir final Path dir) throws Exception {
        final Path root = GitTest.repo(Files.createDirectories(dir.resolve("repo")).toRealPath());
        final List<Path> moved = new CopyOnWriteArrayList<>();
        try (final ToolsAdapter tools = adapter(binIn(dir.resolve("bin"), moved))) {
            tools.removeFiles(root.toString(), List.of("added.txt", "src/main/A.java"));
            final Intent.Notify n = sink.await(Intent.Notify.class, WAIT);
            assertThat(n.text()).isEqualTo("Moved 2 files to the Trash");
        }
        try (final Git git = new Git()) {
            assertThat(git.status(root).status().changes())
                    .as("the added file is gone from the index too; the tracked one is a removal to commit")
                    .contains(new RepoStatus.FileChange("src/main/A.java", "", RepoStatus.Kind.DELETED))
                    .extracting(RepoStatus.FileChange::path).doesNotContain("added.txt");
        }
    }

    /// An unstage that takes half a second, asked for just before quitting: the close lets it finish instead of killing
    /// git mid-write, which would leave the repository's `index.lock` behind.
    @Test
    void aRepositoryWriteAskedForBeforeCloseFinishes(@TempDir final Path dir) throws Exception {
        final Path written = dir.resolve("written");
        final Path fake = dir.resolve("slow-git.sh");
        // a git whose restore takes a while and then says it is done; every other command answers nothing
        Files.writeString(fake, """
                #!/bin/sh
                case "$*" in
                  *restore*) sleep 0.5; echo done > '%s' ;;
                esac
                exit 0
                """.formatted(written));
        assertThat(fake.toFile().setExecutable(true)).isTrue();
        final ToolsAdapter tools = new ToolsAdapter(sink, new ConsoleRegistry(),
                () -> new ToolSettings(Optional.empty(), System.getProperty("java.home")),
                ToolsAdapter.Trash.NONE, new Git(fake.toString()));
        tools.unstage(dir.toString(), List.of("a.txt"));

        tools.close();

        assertThat(written).as("the unstage ran to its end before close returned").exists();
    }

    private static FolderRoot folder(final String name, final Path path) {
        return new FolderRoot(name, path.toString(), "", List.of());
    }

    /** The names of the entries at the top of a folder's tree as sent. */
    private static List<String> labels(final Intent.FolderLoaded loaded) {
        return loaded.tree().children().stream().map(ViewSpec.TreeNode::label).toList();
    }

    /** A git that answers {@code status} only once the file {@code go} exists, and anything else at once. */
    private static Git gatedGit(final Path dir, final Path go) throws IOException {
        final Path fake = dir.resolve("gated-git.sh");
        Files.writeString(fake, """
                #!/bin/sh
                case "$*" in
                  *status*) while [ ! -e '%s' ]; do sleep 0.05; done ;;
                esac
                exec git "$@"
                """.formatted(go));
        assertThat(fake.toFile().setExecutable(true)).isTrue();
        return new Git(fake.toString());
    }

    /** The paths of the untracked changes of the one repository sent. */
    private static List<String> untracked(final Intent.ReposLoaded loaded) {
        return loaded.repos().stream().flatMap(r -> r.changes().stream())
                .filter(c -> c.kind() == RepoStatus.Kind.UNTRACKED).map(RepoStatus.FileChange::path).toList();
    }

    /** A Trash that moves each file into {@code bin}, keeping what went there by its old path. */
    private static ToolsAdapter.Trash binIn(final Path bin, final List<Path> moved) {
        return file -> {
            Files.createDirectories(bin);
            Files.move(file, bin.resolve(moved.size() + "-" + file.getFileName()));
            moved.add(file);
            return true;
        };
    }

    private ToolsAdapter adapter() {
        return new ToolsAdapter(sink, new ConsoleRegistry(),
                () -> new ToolSettings(Optional.empty(), System.getProperty("java.home")));
    }

    private ToolsAdapter adapter(final Git git) {
        return new ToolsAdapter(sink, new ConsoleRegistry(),
                () -> new ToolSettings(Optional.empty(), System.getProperty("java.home")),
                ToolsAdapter.Trash.NONE, git);
    }

    private ToolsAdapter adapter(final ToolsAdapter.Trash trash) {
        return new ToolsAdapter(sink, new ConsoleRegistry(),
                () -> new ToolSettings(Optional.empty(), System.getProperty("java.home")), trash);
    }
}
