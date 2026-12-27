package dev.marregui.comando.tools;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.loop.Processes;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.RepoStatus;

/**
 * The git command line: which repositories a folder belongs to, what {@code git status} says of one, a changed file's
 * two versions, and the runs the comparison window's writes and the kit's backups ask for. Every run is bounded in time
 * and in output, takes no optional lock (so it never holds up the user's own git commands), never asks for
 * credentials, and ends when this closes.
 */
final class Git implements AutoCloseable {

    /** A run still going after this is killed (record 68). */
    static final long TIMEOUT_MILLIS = 10_000;
    /** Output kept per run at most; a status past it is cut, a file past it not compared (record 68). */
    static final int MAX_OUTPUT = 32 * 1024 * 1024;
    /** A version larger than this is not compared (record 68). */
    static final int MAX_FILE_BYTES = 4 * 1024 * 1024;
    /**
     * Repositories found directly inside a folder at most; set with the first version, no measurement recorded.
     */
    static final int MAX_REPOS = 20;
    /** The bytes looked at for a NUL, as git does, to tell a binary file. */
    private static final int BINARY_PROBE = 8_000;
    private static final String LFS_POINTER = "version https://git-lfs.github.com/spec/";

    private final String git;
    private final Set<Process> live = ConcurrentHashMap.newKeySet();
    /** Written by the thread that closes the tools; read by every thread about to start a run. */
    private volatile boolean closed;

    Git() {
        this("git");
    }

    /** With the command to run; tests name a fake. */
    Git(final String git) {
        this.git = git;
    }

    /** Kills the runs still going; none starts after. */
    @Override
    public void close() {
        closed = true;
        for (final Process p : live) {
            kill(p);
        }
    }

    /**
     * The repositories {@code folder} belongs to: the one that holds it, else those directly inside it, by name. A
     * repository is a folder with a {@code .git} entry (a folder, or a file for a worktree or a submodule). The
     * entry is checked following links, the one form of {@link Files#exists} that does not throw inside the JDK for an
     * absent path: this runs on every poll, and the form without links threw a {@code NoSuchFileException} per
     * absent entry, about two a second on an idle comando (jfrq-live, 2026-10-29).
     */
    static List<Path> repos(final Path folder) {
        final Path start = folder.toAbsolutePath().normalize();
        for (Path p = start; p != null; p = p.getParent()) {
            if (Files.exists(p.resolve(".git"))) {
                return List.of(p);
            }
        }
        if (!Files.isDirectory(start)) {
            return List.of();
        }
        try (final Stream<Path> list = Files.list(start)) {
            return list.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && Files.exists(p.resolve(".git")))
                    .sorted(Comparator.comparing(Path::toString)).limit(MAX_REPOS).toList();
        } catch (final IOException | UncheckedIOException _) {
            return List.of();
        }
    }

    /**
     * The repository at {@code root} as {@code git status} reads it; a failure is a status that says why. A folder git
     * does not track is one change, not a change per file in it: 10,672 untracked files gave 1.2 MB of output per
     * read, against 5 KB this way, for the same 0.36 s of git's own time (2026-12-18).
     */
    Read status(final Path root) {
        Run r;
        try {
            r = run(root, List.of("status", "--porcelain=v2", "-z", "--branch", "--ignored=matching",
                    "--untracked-files=normal"));
        } catch (final IOException e) {
            return new Read(RepoStatus.failed(root.toString(), e.getMessage() == null ? "git cannot be run"
                    : e.getMessage()), Set.of());
        }
        if (r.exit() != 0) {
            final String why = r.exit() < 0 ? "git status took longer than " + TIMEOUT_MILLIS / 1000 + " s"
                    : r.err().isBlank() ? "git status failed with exit code " + r.exit() : r.err().strip();
            return new Read(RepoStatus.failed(root.toString(), why), Set.of());
        }
        return parse(root, r.out(), r.cut());
    }

    /**
     * {@code git status --porcelain=v2 -z --branch --ignored=matching} output as a status: the changes ordered by
     * path and cut at {@link RepoStatus#MAX_CHANGES}, and the ignored entries as absolute paths. An untracked folder
     * is one {@link RepoStatus.Kind#UNTRACKED} change whose path keeps git's trailing {@code /}. {@code cut} says the
     * output itself was cut, so the changes are not all there.
     */
    static Read parse(final Path root, final byte[] out, final boolean cut) {
        final String text = new String(out, StandardCharsets.UTF_8);
        final String[] records = text.split("\0", -1);
        String branch = "";
        String head = "";
        final List<RepoStatus.FileChange> changes = new ArrayList<>();
        final Set<Path> ignored = new HashSet<>();
        for (int i = 0; i < records.length; i++) {
            final String rec = records[i];
            if (rec.isEmpty()) {
                continue;
            }
            switch (rec.charAt(0)) {
                case '#' -> {
                    if (rec.startsWith("# branch.head ")) {
                        branch = rec.substring("# branch.head ".length());
                    } else if (rec.startsWith("# branch.oid ")) {
                        final String oid = rec.substring("# branch.oid ".length());
                        head = oid.equals("(initial)") ? "" : oid;
                    }
                }
                case '1' -> {
                    final String[] f = rec.split(" ", 9);
                    if (f.length == 9) {
                        kind(f[1]).ifPresent(k -> changes.add(new RepoStatus.FileChange(f[8], "", k)));
                    }
                }
                case '2' -> {
                    final String[] f = rec.split(" ", 10);
                    // the path it had follows as a record of its own
                    final String from = i + 1 < records.length ? records[++i] : "";
                    if (f.length == 10) {
                        final boolean copied = f[1].charAt(0) == 'C';
                        if (f[1].length() > 1 && f[1].charAt(1) == 'D') {
                            // renamed in the index, then deleted: against HEAD the old path is gone, a copy's stays
                            if (!copied) {
                                changes.add(new RepoStatus.FileChange(from, "", RepoStatus.Kind.DELETED));
                            }
                        } else {
                            changes.add(new RepoStatus.FileChange(f[9], from,
                                    copied ? RepoStatus.Kind.COPIED : RepoStatus.Kind.RENAMED));
                        }
                    }
                }
                case 'u' -> {
                    final String[] f = rec.split(" ", 11);
                    if (f.length == 11) {
                        changes.add(new RepoStatus.FileChange(f[10], "", RepoStatus.Kind.CONFLICTED));
                    }
                }
                case '?' -> {
                    if (rec.length() > 2) {
                        changes.add(new RepoStatus.FileChange(rec.substring(2), "", RepoStatus.Kind.UNTRACKED));
                    }
                }
                case '!' -> {
                    if (rec.length() > 2) {
                        final String p = rec.substring(2);
                        ignored.add(root.resolve(p.endsWith("/") ? p.substring(0, p.length() - 1) : p));
                    }
                }
                default -> {
                }
            }
        }
        changes.sort(Comparator.comparing(RepoStatus.FileChange::path));
        final boolean truncated = cut || changes.size() > RepoStatus.MAX_CHANGES;
        final List<RepoStatus.FileChange> kept = changes.size() > RepoStatus.MAX_CHANGES
                ? changes.subList(0, RepoStatus.MAX_CHANGES) : changes;
        return new Read(new RepoStatus(root.toString(), branch, kept, truncated, "", head), ignored);
    }

    /**
     * How an ordinary entry's {@code XY} (index, then working tree) differs from {@code HEAD}, both counted; empty for
     * a file added to the index and deleted from the tree, which {@code HEAD} never had. A file only meant to be added
     * ({@code git add -N}, {@code .A}) is added.
     */
    static Optional<RepoStatus.Kind> kind(final String xy) {
        final char x = xy.charAt(0);
        final char y = xy.length() > 1 ? xy.charAt(1) : '.';
        if (x == 'A' || x == '.' && y == 'A') {
            return y == 'D' ? Optional.empty() : Optional.of(RepoStatus.Kind.ADDED);
        }
        if (x == 'D' || y == 'D') {
            return Optional.of(RepoStatus.Kind.DELETED);
        }
        return Optional.of(RepoStatus.Kind.MODIFIED);
    }

    /**
     * {@code change}'s version in {@code HEAD} and its version in the working tree. A file {@code HEAD} did not have,
     * or the tree no longer has, is empty on that side; a binary file, a version past {@link #MAX_FILE_BYTES} or one
     * that cannot be read gives a note instead.
     */
    ChangeTexts texts(final Path root, final RepoStatus.FileChange change) {
        final String rootName = root.toString();
        byte[] before = new byte[0];
        if (change.kind() != RepoStatus.Kind.ADDED && change.kind() != RepoStatus.Kind.UNTRACKED) {
            Run r;
            try {
                r = run(root, List.of("cat-file", "-p", "HEAD:" + change.headPath()));
            } catch (final IOException e) {
                return ChangeTexts.noted(rootName, change, "git cannot be run: " + e.getMessage());
            }
            if (r.cut() || r.out().length > MAX_FILE_BYTES) {
                return ChangeTexts.noted(rootName, change, "larger than " + MAX_FILE_BYTES / (1024 * 1024)
                        + " MB: not compared");
            }
            if (r.exit() < 0) {
                return ChangeTexts.noted(rootName, change, "git took longer than " + TIMEOUT_MILLIS / 1000
                        + " s to read the HEAD version");
            }
            if (r.exit() != 0 && !notInHead(root, change.headPath())) {
                return ChangeTexts.noted(rootName, change,
                        submodule(root, change.headPath()) ? "a submodule: not compared"
                        : "the HEAD version cannot be read: " + r.err().strip());
            }
            // a file HEAD does not hold, as in a repository without commits: nothing before
            before = r.exit() == 0 ? r.out() : new byte[0];
        }
        byte[] after = new byte[0];
        if (change.kind() != RepoStatus.Kind.DELETED) {
            final Path file = root.resolve(change.path());
            try {
                if (Files.isSymbolicLink(file)) {
                    // git stores a link as the path it points to, and so it is compared
                    after = Files.readSymbolicLink(file).toString().getBytes(StandardCharsets.UTF_8);
                } else if (Files.isDirectory(file)) {
                    return ChangeTexts.noted(rootName, change, change.kind() == RepoStatus.Kind.UNTRACKED
                            ? "a folder git does not track: not compared"
                            : "a folder, such as a submodule: not compared");
                } else if (Files.size(file) > MAX_FILE_BYTES) {
                    return ChangeTexts.noted(rootName, change, "larger than " + MAX_FILE_BYTES / (1024 * 1024)
                            + " MB: not compared");
                } else {
                    after = Mapped.bytes(file);
                }
            } catch (final IOException e) {
                return ChangeTexts.noted(rootName, change, "cannot be read: " + e.getMessage());
            }
        }
        if (binary(before) || binary(after)) {
            return ChangeTexts.noted(rootName, change, "a binary file: not compared");
        }
        final String b = new String(before, StandardCharsets.UTF_8);
        String a = new String(after, StandardCharsets.UTF_8);
        if (b.startsWith(LFS_POINTER)) {
            return ChangeTexts.noted(rootName, change, "stored in Git LFS: not compared");
        }
        if (a.indexOf('\r') >= 0 && b.indexOf('\r') < 0 && convertsLineEnds(root)) {
            // what git compares: the tree's line ends as they would be committed
            a = a.replace("\r\n", "\n");
        }
        return new ChangeTexts(rootName, change, b, a, "");
    }

    static boolean binary(final byte[] b) {
        for (int i = 0; i < Math.min(b.length, BINARY_PROBE); i++) {
            if (b[i] == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Runs git in {@code dir} through {@link Processes}: its output goes to files, not a pipe a thread reads, and a run
     * past {@link #TIMEOUT_MILLIS} is killed.
     */
    Run run(final Path dir, final List<String> args) throws IOException {
        return run(dir, args, TIMEOUT_MILLIS);
    }

    /** As {@link #run(Path, List)}, killed after {@code timeoutMillis}: a run that talks to a remote takes longer. */
    Run run(final Path dir, final List<String> args, final long timeoutMillis) throws IOException {
        if (closed) {
            throw new IOException("closed");
        }
        final List<String> cmd = new ArrayList<>(args.size() + 4);
        cmd.add(git);
        cmd.add("--no-optional-locks");
        cmd.add("-C");
        cmd.add(dir.toString());
        cmd.addAll(args);
        final Process[] started = new Process[1];
        try {
            final Processes.Result r = Processes.run(cmd, env -> {
                env.put("GIT_OPTIONAL_LOCKS", "0");
                env.put("GIT_TERMINAL_PROMPT", "0");
                // git's messages in English whatever the user's locale: the notes quote them
                env.put("LC_ALL", "C");
            }, null, null, Duration.ofMillis(timeoutMillis), MAX_OUTPUT, 4_096, p -> {
                started[0] = p;
                live.add(p);
                // re-checked after the add: a close since the check above may have gone through the live runs before
                // this one was among them
                if (closed) {
                    kill(p);
                }
            });
            return new Run(r.exitCode(), r.stdout(), r.stderr(), r.cut());
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return new Run(-1, new byte[0], "interrupted", false);
        } finally {
            if (started[0] != null) {
                live.remove(started[0]);
            }
        }
    }

    private static void kill(final Process p) {
        Processes.descendants(p.toHandle()).forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }

    /**
     * Whether {@code HEAD} holds no {@code path}, or there is no {@code HEAD}, by the exit code of {@code git rev-parse
     * --verify -q}: 1 when the name resolves to nothing. Any other failure (git refused the repository, or did not run)
     * answers false, so the read that asked fails visibly.
     */
    private boolean notInHead(final Path root, final String path) {
        try {
            return run(root, List.of("rev-parse", "--verify", "-q", "HEAD:" + path)).exit() == 1;
        } catch (final IOException _) {
            return false;
        }
    }

    /**
     * Whether {@code path} is a submodule in {@code HEAD}: its entry there has mode 160000, a commit of another
     * repository.
     */
    private boolean submodule(final Path root, final String path) {
        try {
            final Run r = run(root, List.of("ls-tree", "HEAD", "--", path));
            return r.exit() == 0 && new String(r.out(), StandardCharsets.UTF_8).startsWith("160000 ");
        } catch (final IOException _) {
            return false;
        }
    }

    /** Whether the repository commits the tree's CRLF line ends as LF ({@code core.autocrlf} true or input). */
    private boolean convertsLineEnds(final Path root) {
        try {
            final Run r = run(root, List.of("config", "--get", "core.autocrlf"));
            final String v = new String(r.out(), StandardCharsets.UTF_8).strip();
            return r.exit() == 0 && (v.equalsIgnoreCase("true") || v.equalsIgnoreCase("input"));
        } catch (final IOException _) {
            return false;
        }
    }

    /**
     * What one status read gives: the status, and the ignored entries the folder tabs (Kit, Brain) leave
     * out.
     */
    record Read(RepoStatus status, Set<Path> ignored) {
        Read {
            ignored = Set.copyOf(ignored);
        }
    }

    /** What a run gave: its exit code, its output, the start of its errors; exit -1 when it did not end in time. */
    record Run(int exit, byte[] out, String err, boolean cut) {
    }
}
