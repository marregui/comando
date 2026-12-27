package dev.marregui.comando.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import dev.marregui.comando.core.model.KitVersion;

/**
 * The kit's root and its brain as git checkouts: the kit's version and the newer releases its remote has, and the
 * backup of either, a commit of everything in it, saying what it adds, pushed to its remote. Each run is bounded, never
 * asks for credentials, and ends when this closes; a step that writes the repository is let finish first, within its
 * bound. Every method blocks: call it off the EDT and the reducer.
 */
public final class KitGit implements AutoCloseable {

    /**
     * {@code ls-remote} and {@code push} talk to a remote: they may take this long. Set with the first version, no
     * measurement recorded.
     */
    static final long REMOTE_MILLIS = 120_000;
    /**
     * A commit of the whole brain may take this long. Set with the first version, no measurement recorded.
     */
    static final long COMMIT_MILLIS = 60_000;
    /** The most files a backup's message lists, one a line; the rest are counted (record 118). */
    static final int LISTED = 200;
    /** The longest a backup's first line grows before its last areas are counted instead (record 118). */
    static final int SUBJECT = 120;
    private static final System.Logger LOG = System.getLogger(KitGit.class.getName());

    private final Git git;
    /** Guards {@link #writing} and {@link #closing}; notified when a write ends. */
    private final Object writes = new Object();
    /** The steps writing a repository now ({@code git add}, {@code git commit}). Guarded by {@link #writes}. */
    private int writing;
    /** Set by {@link #close}: no write starts after it. Guarded by {@link #writes}. */
    private boolean closing;

    public KitGit() {
        this(new Git());
    }

    KitGit(final Git git) {
        this.git = git;
    }

    /**
     * The kit's version, {@code git describe --tags --always} in {@code root}, and the releases newer than it on
     * {@code origin}; unknown when the root is no checkout. A remote that does not answer leaves the newer releases
     * unknown, and says why.
     */
    public KitVersion version(final Path root) {
        Git.Run describe;
        try {
            describe = git.run(root, List.of("describe", "--tags", "--always"));
        } catch (final IOException _) {
            return KitVersion.UNKNOWN;
        }
        if (describe.exit() != 0) {
            return KitVersion.UNKNOWN;
        }
        final String described = text(describe);
        try {
            final Git.Run tags = git.run(root, List.of("ls-remote", "--tags", "origin"), REMOTE_MILLIS);
            if (tags.exit() != 0) {
                return KitVersion.of(described, "").failedRemote(why("git ls-remote", tags, REMOTE_MILLIS));
            }
            return KitVersion.of(described, text(tags));
        } catch (final IOException e) {
            return KitVersion.of(described, "").failedRemote(e.getMessage());
        }
    }

    /** Whether {@code repo} is the top folder of a git repository that has a remote, so it can be backed up. */
    public boolean canBackUp(final Path repo) {
        try {
            final Git.Run top = git.run(repo, List.of("rev-parse", "--show-toplevel"));
            if (top.exit() != 0 || !Path.of(text(top)).toRealPath().equals(repo.toRealPath())) {
                return false;
            }
            final Git.Run remotes = git.run(repo, List.of("remote"));
            return remotes.exit() == 0 && !text(remotes).isEmpty();
        } catch (final IOException | RuntimeException _) {
            return false;
        }
    }

    /** Backs the brain up: {@link #backUp(Path, String, LocalDate)} as {@code Brain}. */
    public String backUp(final Path brain, final LocalDate today) throws IOException {
        return backUp(brain, "Brain", today);
    }

    /**
     * Backs {@code repo} up: {@code git add -A}, a commit when anything changed whose message says what it adds (a
     * first line {@code <what> backup <date>: } with the counts of each top folder, then one line a file), and
     * {@code git push}. Answers what was done, for the notice; throws, saying which step failed and git's message, when
     * one fails.
     */
    public String backUp(final Path repo, final String what, final LocalDate today) throws IOException {
        if (!canBackUp(repo)) {
            throw new IOException(repo + " is not a git repository with a remote");
        }
        write(repo, List.of("add", "-A"), "git add");
        final Git.Run staged = git.run(repo, List.of("diff", "--cached", "--quiet"), COMMIT_MILLIS);
        final boolean changed = staged.exit() == 1;
        if (staged.exit() != 0 && !changed) {
            throw new IOException(why("git diff --cached", staged, COMMIT_MILLIS));
        }
        String subject = "";
        if (changed) {
            final Git.Run names = step(repo, List.of("-c", "core.quotePath=false", "diff", "--cached", "--name-status",
                    "-M"), COMMIT_MILLIS, "git diff --cached --name-status");
            final List<Change> list = changes(text(names));
            subject = subject(what, today, list);
            write(repo, List.of("commit", "-m", subject, "-m", body(list)), "git commit");
        }
        final String head = text(step(repo, List.of("rev-parse", "--short", "HEAD"), Git.TIMEOUT_MILLIS,
                "git rev-parse"));
        step(repo, List.of("push"), REMOTE_MILLIS, "git push");
        return changed ? "committed " + head + " \"" + subject + "\" and pushed it"
                : "nothing to commit; pushed " + head;
    }

    /**
     * Lets a step writing a repository finish, at most {@link #COMMIT_MILLIS}, its own bound; then kills every git run
     * left, a push or a read, which do not write the index.
     */
    @Override
    public void close() {
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(COMMIT_MILLIS);
        final int cut;
        synchronized (writes) {
            closing = true;
            try {
                for (long leftNanos = deadlineNanos - System.nanoTime(); writing > 0 && leftNanos > 0;
                     leftNanos = deadlineNanos - System.nanoTime()) {
                    TimeUnit.NANOSECONDS.timedWait(writes, leftNanos);
                }
            } catch (final InterruptedException _) {
                // the closing thread was told to stop: what is still writing is killed below
                Thread.currentThread().interrupt();
            }
            cut = writing;
        }
        if (cut > 0) {
            LOG.log(System.Logger.Level.WARNING, "git write still running at close, killed [owner=kit-git, writing="
                    + cut + ", waitMillis=" + COMMIT_MILLIS + ']');
        }
        git.close();
    }

    /** {@code git diff --name-status -M}'s lines as changes; a line git adds that is none of these is skipped. */
    static List<Change> changes(final String nameStatus) {
        final List<Change> out = new ArrayList<>();
        for (final String line : nameStatus.lines().toList()) {
            final String[] f = line.split("\t");
            if (f.length < 2 || f[0].isEmpty()) {
                continue;
            }
            switch (f[0].charAt(0)) {
                case 'A' -> out.add(new Change("added", f[1], ""));
                case 'D' -> out.add(new Change("removed", f[1], ""));
                case 'R' -> out.add(f.length > 2 ? new Change("renamed", f[2], f[1]) : new Change("changed", f[1], ""));
                case 'C' -> out.add(new Change("added", f.length > 2 ? f[2] : f[1], ""));
                default -> out.add(new Change("changed", f[1], ""));
            }
        }
        return out;
    }

    /**
     * The first line: {@code Brain backup 2026-10-28: MEMORY 2 changed; SCRATCHPAD 3 added, 1 changed}, each top folder
     * (a file at the top is its own) with its counts in the order added, changed, renamed, removed; the areas past
     * {@link #SUBJECT} characters are counted at its end.
     */
    static String subject(final String what, final LocalDate today, final List<Change> list) {
        final Map<String, Map<String, Integer>> areas = new LinkedHashMap<>();
        for (final Change c : list) {
            final String area = c.path().contains("/") ? c.path().substring(0, c.path().indexOf('/')) : c.path();
            areas.computeIfAbsent(area, _ -> new LinkedHashMap<>()).merge(c.verb(), 1, Integer::sum);
        }
        final StringBuilder out = new StringBuilder(what + " backup " + today + ":");
        int shown = 0;
        for (final Map.Entry<String, Map<String, Integer>> a : areas.entrySet()) {
            final List<String> counts = new ArrayList<>();
            for (final String verb : List.of("added", "changed", "renamed", "removed")) {
                final Integer n = a.getValue().get(verb);
                if (n != null) {
                    counts.add(n + " " + verb);
                }
            }
            final String part = (shown == 0 ? " " : "; ") + a.getKey() + " " + String.join(", ", counts);
            final int left = areas.size() - shown;
            if (shown > 0 && out.length() + part.length() > SUBJECT) {
                out.append("; ").append(left).append(left == 1 ? " more area" : " more areas");
                break;
            }
            out.append(part);
            shown++;
        }
        return out.toString();
    }

    /**
     * One line a file, {@code added MEMORY/x.md} or {@code renamed a.md -> b.md}, the first {@link #LISTED}, then how
     * many more.
     */
    static String body(final List<Change> list) {
        final List<String> lines = new ArrayList<>();
        for (final Change c : list.subList(0, Math.min(LISTED, list.size()))) {
            lines.add(c.verb() + " " + (c.from().isEmpty() ? c.path() : c.from() + " -> " + c.path()));
        }
        if (list.size() > LISTED) {
            lines.add("and " + (list.size() - LISTED) + " more");
        }
        return String.join("\n", lines);
    }

    private static String why(final String what, final Git.Run r, final long millis) {
        if (r.exit() < 0) {
            return what + " took longer than " + millis / 1000 + " s";
        }
        final String err = r.err().strip();
        if (err.isEmpty()) {
            return what + " failed with exit code " + r.exit();
        }
        // git's own verdict line, else its first: a push begins with the remote's address
        final String line = err.lines().filter(l -> l.startsWith("fatal:") || l.startsWith("error:")).findFirst()
                .orElse(err.lines().findFirst().orElse(err));
        return what + " failed: " + line.strip();
    }

    private static String text(final Git.Run r) {
        return new String(r.out(), StandardCharsets.UTF_8).strip();
    }

    private Git.Run step(final Path dir, final List<String> args, final long millis, final String what)
            throws IOException {
        final Git.Run r = git.run(dir, args, millis);
        if (r.exit() != 0) {
            throw new IOException(why(what, r, millis));
        }
        return r;
    }

    /**
     * A step that writes the repository's index or refs: {@link #close} waits for it, as git killed mid-write leaves
     * {@code .git/index.lock} behind and the user's next git command fails. Refused once closing has begun.
     */
    private Git.Run write(final Path dir, final List<String> args, final String what) throws IOException {
        synchronized (writes) {
            if (closing) {
                throw new IOException(what + " not started: closing [repo=" + dir + ']');
            }
            writing++;
        }
        try {
            return step(dir, args, COMMIT_MILLIS, what);
        } finally {
            synchronized (writes) {
                writing--;
                writes.notifyAll();
            }
        }
    }

    /** One file a backup commits: added, changed, removed or renamed (from {@code from}). */
    record Change(String verb, String path, String from) {
    }
}
