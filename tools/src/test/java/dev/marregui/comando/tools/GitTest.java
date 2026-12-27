package dev.marregui.comando.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.RepoStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// [Git] runs git for the folder tabs (Kit, Brain, Scratchpad) and the Changes view: status, the two texts of a change,
/// and the repositories of a folder.
/// - Status lists every kind of change, the branch and the ignored folders; a missing git is a status that says so.
/// - An untracked folder is one change, its path ending in `/`, however many files it holds.
/// - A change's texts are `HEAD`'s version and the working tree's; binary files and submodules are not compared.
/// - A repository without commits, or a path missing from `HEAD`, has nothing before, whatever the user's locale.
/// - Line ends compare as git commits them, and a link as its target.
/// - A folder's repositories are the one above it or those directly inside it.
/// - A run whose process starts while git closes is killed as it starts.
/// - [Git#parse] reads every record kind and keeps at most [RepoStatus#MAX_CHANGES] changes, saying so.
class GitTest {

    /**
     * Runs git in {@code dir} as a test sets a repository up, with an identity of its own and no user configuration.
     */
    static void git(final Path dir, final String... args) throws IOException, InterruptedException {
        final List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c",
                "commit.gpgsign=false", "-c", "init.defaultBranch=main", "-C", dir.toString()));
        cmd.addAll(List.of(args));
        final ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        final Process p = pb.start();
        final String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as("git %s: %s", String.join(" ", args), out).isZero();
    }

    /**
     * A repository with one of each: a file changed, one added to the index, one deleted, one renamed in the index, one
     * untracked inside an untracked folder, and an ignored folder of build output.
     */
    static Path repo(final Path dir) throws Exception {
        git(dir, "init", "-q");
        Files.writeString(dir.resolve(".gitignore"), "dist/\n");
        Files.createDirectories(dir.resolve("src/main"));
        Files.writeString(dir.resolve("src/main/A.java"), "class A {\n    int x = 1;\n}\n");
        Files.writeString(dir.resolve("gone.txt"), "bye\n");
        Files.writeString(dir.resolve("old.txt"), "same\n");
        git(dir, "add", "-A");
        git(dir, "commit", "-q", "-m", "first");
        Files.writeString(dir.resolve("src/main/A.java"), "class A {\n    int x = 2;\n}\n");
        Files.writeString(dir.resolve("added.txt"), "new\n");
        git(dir, "add", "added.txt");
        Files.delete(dir.resolve("gone.txt"));
        git(dir, "mv", "old.txt", "new name.txt");
        Files.createDirectories(dir.resolve("notes/deep"));
        Files.writeString(dir.resolve("notes/deep/n.md"), "# n\n");
        Files.createDirectories(dir.resolve("dist"));
        Files.writeString(dir.resolve("dist/bundle.js"), "x");
        return dir;
    }

    /// In a test repository with a modified, added, deleted, renamed and untracked file, status reports branch `main`,
    /// no error, each change with its kind, the untracked folder `notes/` as one change, not its file, and `dist` as
    /// the ignored folder.
    @Test
    void statusListsEveryKindOfChangeAndTheIgnoredFolder(@TempDir final Path dir) throws Exception {
        final Path root = repo(dir.toRealPath());
        try (final Git git = new Git()) {
            final Git.Read read = git.status(root);
            final RepoStatus s = read.status();
            assertThat(s.error()).isEmpty();
            assertThat(s.branch()).isEqualTo("main");
            assertThat(s.changes()).containsExactly(
                    new RepoStatus.FileChange("added.txt", "", RepoStatus.Kind.ADDED),
                    new RepoStatus.FileChange("gone.txt", "", RepoStatus.Kind.DELETED),
                    new RepoStatus.FileChange("new name.txt", "old.txt", RepoStatus.Kind.RENAMED),
                    new RepoStatus.FileChange("notes/", "", RepoStatus.Kind.UNTRACKED),
                    new RepoStatus.FileChange("src/main/A.java", "", RepoStatus.Kind.MODIFIED));
            assertThat(read.ignored()).containsExactly(root.resolve("dist"));
        }
    }

    /// An untracked folder holding many files, one of them ignored, is one UNTRACKED change `work/`, not one per file,
    /// and the ignored file inside it is still among the ignored entries. Its texts carry a note, not a comparison.
    @Test
    void anUntrackedFolderIsOneChangeAndItsIgnoredFilesStayIgnored(@TempDir final Path dir) throws Exception {
        final Path root = repo(dir.toRealPath());
        Files.writeString(root.resolve(".gitignore"), "dist/\n*.pyc\n");
        Files.createDirectories(root.resolve("work/sub"));
        for (int i = 0; i < 50; i++) {
            Files.writeString(root.resolve("work/sub/f" + i + ".md"), "f\n");
        }
        Files.writeString(root.resolve("work/x.pyc"), "x");
        try (final Git git = new Git()) {
            final Git.Read read = git.status(root);
            assertThat(read.status().changes()).filteredOn(c -> c.kind() == RepoStatus.Kind.UNTRACKED)
                    .extracting(RepoStatus.FileChange::path).containsExactly("notes/", "work/");
            assertThat(read.ignored()).containsExactlyInAnyOrder(root.resolve("dist"), root.resolve("work/x.pyc"));
            final ChangeTexts t = git.texts(root, new RepoStatus.FileChange("work/", "", RepoStatus.Kind.UNTRACKED));
            assertThat(t.note()).isEqualTo("a folder git does not track: not compared");
        }
    }

    /// A `? dir/` record parses as one UNTRACKED change whose path keeps the trailing `/`, beside a file's record.
    @Test
    void parseKeepsAnUntrackedFolderAsOneChangeWithItsSlash() {
        final String out = String.join("\0", "? scratch/work/", "? a.txt", "");
        assertThat(Git.parse(Path.of("/r"), out.getBytes(StandardCharsets.UTF_8), false).status().changes())
                .containsExactly(
                new RepoStatus.FileChange("a.txt", "", RepoStatus.Kind.UNTRACKED),
                new RepoStatus.FileChange("scratch/work/", "", RepoStatus.Kind.UNTRACKED));
    }

    /// A modified file's texts are `HEAD`'s and the working tree's; a rename keeps one text on both sides, a deletion
    /// has nothing after, an untracked file nothing before.
    @Test
    void textsAreHeadsVersionAndTheWorkingTrees(@TempDir final Path dir) throws Exception {
        final Path root = repo(dir.toRealPath());
        try (final Git git = new Git()) {
            final ChangeTexts modified = git.texts(root, new RepoStatus.FileChange("src/main/A.java", "",
                    RepoStatus.Kind.MODIFIED));
            assertThat(modified.note()).isEmpty();
            assertThat(modified.before()).contains("x = 1");
            assertThat(modified.after()).contains("x = 2");
            final ChangeTexts renamed = git.texts(root, new RepoStatus.FileChange("new name.txt", "old.txt",
                    RepoStatus.Kind.RENAMED));
            assertThat(renamed.before()).isEqualTo("same\n");
            assertThat(renamed.after()).isEqualTo("same\n");
            final ChangeTexts deleted = git.texts(root, new RepoStatus.FileChange("gone.txt", "",
                    RepoStatus.Kind.DELETED));
            assertThat(deleted.before()).isEqualTo("bye\n");
            assertThat(deleted.after()).isEmpty();
            final ChangeTexts untracked = git.texts(root, new RepoStatus.FileChange("notes/deep/n.md", "",
                    RepoStatus.Kind.UNTRACKED));
            assertThat(untracked.before()).isEmpty();
            assertThat(untracked.after()).isEqualTo("# n\n");
        }
    }

    /// A binary file's change carries a note saying it is binary and no text after.
    @Test
    void aBinaryFileIsNotCompared(@TempDir final Path dir) throws Exception {
        final Path root = dir.toRealPath();
        git(root, "init", "-q");
        Files.write(root.resolve("b.bin"), new byte[]{1, 0, 2});
        try (final Git git = new Git()) {
            final ChangeTexts t = git.texts(root, new RepoStatus.FileChange("b.bin", "", RepoStatus.Kind.UNTRACKED));
            assertThat(t.note()).contains("binary");
            assertThat(t.after()).isEmpty();
        }
    }

    /// Before the first commit an added file lists as ADDED, and its texts are nothing before and the file after.
    @Test
    void aRepositoryWithoutCommitsHasNothingBefore(@TempDir final Path dir) throws Exception {
        final Path root = dir.toRealPath();
        git(root, "init", "-q");
        Files.writeString(root.resolve("a.txt"), "a\n");
        git(root, "add", "a.txt");
        try (final Git git = new Git()) {
            assertThat(git.status(root).status().changes()).containsExactly(new RepoStatus.FileChange("a.txt", "",
                    RepoStatus.Kind.ADDED));
            final ChangeTexts t = git.texts(root, new RepoStatus.FileChange("a.txt", "", RepoStatus.Kind.MODIFIED));
            assertThat(t.before()).isEmpty();
            assertThat(t.after()).isEqualTo("a\n");
        }
    }

    /// With git started from a German locale (`LANG=de_DE.UTF-8`, `LANGUAGE=de`, as comando launched from such a
    /// shell passes on), a file not in `HEAD` still has nothing before and no note, since git's messages are read in
    /// English. Skipped where git has no German messages, as the case cannot arise there.
    @Test
    void aPathMissingFromHeadReadsAsNothingBeforeWhateverTheUsersLocale(@TempDir final Path dir) throws Exception {
        final Path root = dir.resolve("repo");
        Files.createDirectories(root);
        git(root, "init", "-q");
        Files.writeString(root.resolve("a.txt"), "a\n");
        git(root, "add", "a.txt");
        // stands in for the environment comando inherits: the user's locale, LC_ALL left as whoever runs it sets it
        final Path german = dir.resolve("german-git.sh");
        Files.writeString(german, "#!/bin/sh\nLANG=de_DE.UTF-8 LANGUAGE=de exec git \"$@\"\n");
        assertThat(german.toFile().setExecutable(true)).isTrue();
        final ProcessBuilder probe = new ProcessBuilder(german.toString(), "-C", root.toString(), "cat-file", "-p",
                "HEAD:a.txt").redirectErrorStream(true);
        probe.environment().remove("LC_ALL");
        final Process p = probe.start();
        final String said = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assumeTrue(!said.isBlank() && !said.startsWith("fatal:"), () -> "git has no German messages here: " + said);

        try (final Git git = new Git(german.toString())) {
            final ChangeTexts t = git.texts(root.toRealPath(), new RepoStatus.FileChange("a.txt", "",
                    RepoStatus.Kind.MODIFIED));
            assertThat(t.note()).as("git said in German: %s", said).isEmpty();
            assertThat(t.before()).isEmpty();
            assertThat(t.after()).isEqualTo("a\n");
        }
    }

    /// With a git executable that does not exist, status answers an error text and no changes instead of failing.
    @Test
    void aMissingGitIsAStatusThatSaysSo(@TempDir final Path dir) throws Exception {
        final Path root = repo(dir.toRealPath());
        try (final Git git = new Git(dir.resolve("no-such-git").toString())) {
            final RepoStatus s = git.status(root).status();
            assertThat(s.error()).isNotEmpty();
            assertThat(s.changes()).isEmpty();
        }
    }

    /// [Git#repos] of a folder deep in a repository is that repository; of a folder holding repositories, each one
    /// directly inside it; of a folder with neither, none.
    @Test
    void reposAreTheOneAboveOrThoseDirectlyInside(@TempDir final Path dir) throws Exception {
        final Path root = dir.toRealPath();
        Files.createDirectories(root.resolve("a/.git"));
        Files.createDirectories(root.resolve("a/sub/deeper"));
        Files.createDirectories(root.resolve("b"));
        Files.writeString(root.resolve("b/.git"), "gitdir: elsewhere\n");
        Files.createDirectories(root.resolve("c"));
        assertThat(Git.repos(root.resolve("a/sub/deeper"))).containsExactly(root.resolve("a"));
        assertThat(Git.repos(root)).containsExactly(root.resolve("a"), root.resolve("b"));
        assertThat(Git.repos(root.resolve("c"))).isEmpty();
    }

    /// [Git#repos] checks a `.git` entry following links, the form of `Files.exists` that throws nothing inside the
    /// JDK for an absent path (it runs on every poll; the form without links threw a `NoSuchFileException` per absent
    /// entry, about two a second on an idle comando). So a `.git` link to nothing is not a repository, above the folder
    /// or inside it.
    @Test
    void aGitLinkToNothingIsNotARepository(@TempDir final Path dir) throws Exception {
        final Path root = dir.toRealPath();
        Files.createDirectories(root.resolve("a/sub"));
        Files.createSymbolicLink(root.resolve("a/.git"), root.resolve("missing"));
        assertThat(Git.repos(root.resolve("a/sub"))).isEmpty();
        assertThat(Git.repos(root)).isEmpty();
    }

    /// Porcelain v2 output with ordinary, renamed, unmerged, untracked and ignored records gives the branch, the
    /// commit, each change with its kind and old path, the ignored paths, and no truncation.
    @Test
    void parseReadsEveryRecordKind() {
        final Path root = Path.of("/r");
        final String out = String.join("\0",
                "# branch.oid c312e98f0a1b2c3d4e5f60718293a4b5c6d7e8f9",
                "# branch.head topic",
                "1 .M N... 100644 100644 100644 a a src/x y.java",
                "1 A. N... 000000 100644 100644 0 a added",
                "1 AD N... 000000 100644 000000 0 a added-then-gone",
                "1 .D N... 100644 100644 000000 a a gone",
                "2 R. N... 100644 100644 100644 a a R100 to", "from",
                "u UU N... 100644 100644 100644 100644 a b c clash",
                "? new dir/f",
                "! build/",
                "! .idea/x.xml", "");
        final Git.Read read = Git.parse(root, out.getBytes(StandardCharsets.UTF_8), false);
        assertThat(read.status().branch()).isEqualTo("topic");
        assertThat(read.status().shortHead()).as("the commit checked out, abbreviated").isEqualTo("c312e98");
        assertThat(Git.parse(root, "# branch.oid (initial)\0# branch.head main\0".getBytes(StandardCharsets.UTF_8),
                false).status().head()).as("before the first commit").isEmpty();
        assertThat(read.status().changes()).containsExactly(
                new RepoStatus.FileChange("added", "", RepoStatus.Kind.ADDED),
                new RepoStatus.FileChange("clash", "", RepoStatus.Kind.CONFLICTED),
                new RepoStatus.FileChange("gone", "", RepoStatus.Kind.DELETED),
                new RepoStatus.FileChange("new dir/f", "", RepoStatus.Kind.UNTRACKED),
                new RepoStatus.FileChange("src/x y.java", "", RepoStatus.Kind.MODIFIED),
                new RepoStatus.FileChange("to", "from", RepoStatus.Kind.RENAMED));
        assertThat(read.ignored()).containsExactlyInAnyOrder(root.resolve("build"), root.resolve(".idea/x.xml"));
        assertThat(read.status().truncated()).isFalse();
    }

    /// An intent-to-add entry reads as ADDED, and a file renamed in the index then deleted reads as its old path
    /// DELETED.
    @Test
    void anIntentToAddIsAddedAndARenameThenDeletedIsTheOldPathDeleted() {
        final String out = String.join("\0",
                "1 .A N... 000000 000000 100644 0 0 intent",
                "2 RD N... 100644 100644 000000 a a R100 moved", "orig", "");
        assertThat(Git.parse(Path.of("/r"), out.getBytes(StandardCharsets.UTF_8), false).status().changes())
                .containsExactly(new RepoStatus.FileChange("intent", "", RepoStatus.Kind.ADDED),
                new RepoStatus.FileChange("orig", "", RepoStatus.Kind.DELETED));
    }

    /// A failed read of a `HEAD` version is "nothing before" only when git's exit code says `HEAD` holds no such path
    /// (a path missing from it, or no `HEAD` at all); git's message decides nothing, so a refusal worded as a missing
    /// path (as a dubious-ownership or a broken repository's would be in another locale) fails visibly.
    @Test
    void onlyGitsExitCodeMakesAPathMissingFromHead(@TempDir final Path dir) throws Exception {
        final Path root = dir.toRealPath().resolve("repo");
        Files.createDirectories(root);
        git(root, "init", "-q");
        Files.writeString(root.resolve("a.txt"), "a\n");
        final RepoStatus.FileChange changed = new RepoStatus.FileChange("a.txt", "", RepoStatus.Kind.MODIFIED);
        try (final Git git = new Git()) {
            assertThat(git.texts(root, changed)).as("no HEAD at all").satisfies(t -> {
                assertThat(t.note()).isEmpty();
                assertThat(t.before()).isEmpty();
            });
            git(root, "add", "a.txt");
            git(root, "commit", "-q", "-m", "first");
            Files.writeString(root.resolve("b.txt"), "b\n");
            assertThat(git.texts(root, new RepoStatus.FileChange("b.txt", "", RepoStatus.Kind.MODIFIED)))
                    .as("a path HEAD lacks").satisfies(t -> {
                        assertThat(t.note()).isEmpty();
                        assertThat(t.before()).isEmpty();
                        assertThat(t.after()).isEqualTo("b\n");
                    });
        }
        final String missing = "echo \"fatal: path 'a.txt' does not exist in 'HEAD'\" >&2\nexit 128\n";
        try (final Git refusing = new Git(fakeGit(dir, "refusing", "exit 128", missing).toString());
             final Git saysOtherwise = new Git(fakeGit(dir, "terse", "exit 1",
                     "echo 'fatal: something else' >&2\nexit 128\n").toString())) {
            assertThat(refusing.texts(root, changed).note()).as("worded as missing, refused by its exit code")
                    .isEqualTo("the HEAD version cannot be read: fatal: path 'a.txt' does not exist in 'HEAD'");
            assertThat(saysOtherwise.texts(root, changed)).as("worded otherwise, missing by its exit code")
                    .satisfies(t -> {
                assertThat(t.note()).isEmpty();
                assertThat(t.before()).isEmpty();
            });
        }
    }

    /// A removed submodule lists as DELETED, and its texts carry the note `a submodule: not compared`.
    @Test
    void aSubmoduleIsNotCompared(@TempDir final Path dir) throws Exception {
        final Path root = dir.toRealPath();
        git(root, "init", "-q");
        Files.writeString(root.resolve("a.txt"), "a\n");
        git(root, "add", "a.txt");
        git(root, "update-index", "--add", "--cacheinfo", "160000,0123456789abcdef0123456789abcdef01234567,sub");
        git(root, "commit", "-q", "-m", "with a submodule");
        git(root, "update-index", "--force-remove", "sub");
        try (final Git git = new Git()) {
            assertThat(git.status(root).status().changes()).containsExactly(new RepoStatus.FileChange("sub", "",
                    RepoStatus.Kind.DELETED));
            final ChangeTexts t = git.texts(root, new RepoStatus.FileChange("sub", "", RepoStatus.Kind.DELETED));
            assertThat(t.note()).isEqualTo("a submodule: not compared");
        }
    }

    /// With `core.autocrlf` set to `input`, a CRLF file compares as the LF text git commits, and a symbolic link
    /// compares as its target path.
    @Test
    void lineEndsAreComparedAsGitCommitsThemAndALinkAsItsTarget(@TempDir final Path dir) throws Exception {
        final Path root = dir.toRealPath();
        git(root, "init", "-q");
        git(root, "config", "core.autocrlf", "input");
        Files.writeString(root.resolve("t.txt"), "one\ntwo\n");
        git(root, "add", "t.txt");
        git(root, "commit", "-q", "-m", "lf");
        Files.writeString(root.resolve("t.txt"), "one\r\nTWO\r\n");
        Files.createSymbolicLink(root.resolve("link"), Path.of("t.txt"));
        try (final Git git = new Git()) {
            final ChangeTexts t = git.texts(root, new RepoStatus.FileChange("t.txt", "", RepoStatus.Kind.MODIFIED));
            assertThat(t.after()).isEqualTo("one\nTWO\n");
            final ChangeTexts link = git.texts(root, new RepoStatus.FileChange("link", "", RepoStatus.Kind.UNTRACKED));
            assertThat(link.after()).isEqualTo("t.txt");
        }
    }

    /// A run that began just before [Git#close], and whose process starts after it, is killed as it starts instead of
    /// going on to its time limit: it ends with SIGKILL's exit code, 137, not with the -1 of a run out of time.
    @Test
    void aRunStartingWhileGitClosesIsKilled(@TempDir final Path dir) throws Exception {
        try (final Git git = new Git(fakeGit(dir, "slow", "exit 1", "exec sleep 30\n").toString())) {
            final Runnable closeGit = git::close;
            // the arguments are read between the check that git is open and the process's start
            final List<String> closesGitWhenRead = new AbstractList<>() {
                @Override
                public String get(final int index) {
                    return "status";
                }

                @Override
                public int size() {
                    closeGit.run();
                    return 1;
                }
            };
            assertThat(git.run(dir, closesGitWhenRead, 5_000L).exit()).isEqualTo(137);
        }
    }

    /// Output with more changes than [RepoStatus#MAX_CHANGES] keeps exactly that many and marks the status truncated.
    @Test
    void parseKeepsAtMostTheBoundAndSaysSo() {
        final StringBuilder out = new StringBuilder();
        for (int i = 0; i < RepoStatus.MAX_CHANGES + 5; i++) {
            out.append("? f").append(String.format("%05d", i)).append('\0');
        }
        final RepoStatus s = Git.parse(Path.of("/r"), out.toString().getBytes(StandardCharsets.UTF_8), false).status();
        assertThat(s.changes()).hasSize(RepoStatus.MAX_CHANGES);
        assertThat(s.truncated()).isTrue();
    }

    /// A git stand-in: `rev-parse` runs `revParse`; every other command runs `rest`.
    private static Path fakeGit(final Path dir, final String name, final String revParse, final String rest)
            throws IOException {
        final Path exe = dir.resolve(name + ".sh");
        Files.writeString(exe, "#!/bin/sh\ncase \"$*\" in *rev-parse*) " + revParse + ";; esac\n" + rest);
        assertThat(exe.toFile().setExecutable(true)).isTrue();
        return exe;
    }
}
