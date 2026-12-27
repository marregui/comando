package dev.marregui.comando.tools;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.console.Console;
import dev.marregui.comando.core.console.ConsoleRegistry;
import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.Errands;
import dev.marregui.comando.core.loop.ExecutorStop;
import dev.marregui.comando.core.loop.Processes;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.model.AtomicFiles;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.ToolPort;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.view.ViewSpec;

/**
 * The tools port: Gradle runs, the folders of the folder tabs (Kit, Brain) and their git repositories, and
 * moves to the Trash. Nothing blocks the caller. A run is a child process an errand waits for while a fork copies its
 * output into the run's console; it ends with {@link Intent.CommandFinished}. A folder read ends in {@link
 * Intent.FolderLoaded}, a move to the Trash in a notice and a read of the open folders. The poll reads the repositories
 * of the open folders, and of every folder while the Changes view is open, then the open folders, whose trees leave out
 * what git ignores; the other repositories are read every {@link #COLD_POLLS} polls. The folder tabs watch no folder
 * while none shows or no comando window is active, so then every repository is read at that slower pace and no tree at
 * all.
 */
public final class ToolsAdapter implements ToolPort, AutoCloseable {

    /**
     * A stopped run's processes still alive this long after SIGTERM get SIGKILL. Set with the first version, no
     * measurement recorded.
     */
    static final long KILL_AFTER_MILLIS = 2_000;
    /**
     * How long a run waits for its output after the process exited. Set with the first version, no measurement
     * recorded.
     */
    static final long DRAIN_MILLIS = 2_000;
    /** How long a quit waits for the repository writes asked for: one git run's own bound. */
    static final Duration REPO_WRITES_DRAIN = Duration.ofMillis(Git.TIMEOUT_MILLIS);
    /**
     * A status read this recently serves a folder read instead of running git again: the pace at which a closed
     * folder's repository is read (record 68).
     */
    static final long REPO_FRESH_MILLIS = 30_000;
    /**
     * A repository's status is not read again by the poll before this many times as long as its last read took, so a
     * slow repository holds at most about a tenth of the poll thread: 90,493 untracked files made one read take
     * 3.2 s against a poll every 5 s (a 40-minute soak of comando, 2026-12-18).
     */
    static final long BACKOFF = 10;
    /**
     * A repository of a closed folder, while the Changes view is closed, is read once in this many polls: every 30 s
     * with a poll every 5 s (record 68).
     */
    static final int COLD_POLLS = 6;

    private static final System.Logger LOG = System.getLogger(ToolsAdapter.class.getName());

    private final IntentSink sink;
    private final ConsoleRegistry consoles;
    /** Read at each run, so a {@code gradle-serial} installed while comando runs serves the next run. */
    private final Supplier<ToolSettings> settings;
    private final Trash trash;
    private final Git git;
    /** Runs, reads and moves to the Trash under way, each on a virtual thread; closed with the adapter. */
    private final Errands errands = new Errands("tools");
    /** One move to the Trash at a time, so two never edit one listing file together. */
    private final ReentrantLock trashing = new ReentrantLock();
    private final Map<Long, Process> running;
    private final Set<Long> cancelled = ConcurrentHashMap.newKeySet();
    private final Set<Long> forgotten = ConcurrentHashMap.newKeySet();
    /**
     * Runs from their start until {@link Intent.CommandFinished} is sent; their consoles must outlive a closed view.
     */
    private final Set<Long> active;
    /** Orders reads of the same folder: a read finishing after a newer one has sent never sends. */
    private final AtomicLong readTickets = new AtomicLong();
    /**
     * The last tree sent per folder, keyed by its settings, not its name: a read with settings since edited is ordered
     * apart from the reads with the new ones. Guarded by itself; a send happens under that lock so sends keep order.
     */
    private final Map<FolderRoot, Sent> sentFolders = new HashMap<>();
    private final ScheduledExecutorService folderPoll =
            Threads.timedStrand("folder-poll");
    /**
     * The latest read of each repository by its root. Written under {@link #repoReading}; read under it, and without
     * it by {@link #ignoredAsLastRead}, which must not wait for a status under way.
     */
    private final Map<Path, RepoRead> repoReads = new ConcurrentHashMap<>();
    /** One status read at a time: the poll's, a newly watched folder's, a folder read for the filter. */
    private final ReentrantLock repoReading = new ReentrantLock();
    /**
     * Reads changes one at a time, in the order asked: the selection moving fast through the Changes view ends on the
     * file it ends on, never on one whose read finished late.
     */
    private final ExecutorService changeReads =
            Threads.strand("change-read");
    /**
     * Changes the working trees and indexes of repositories one at a time, in the order asked, then reads the
     * repositories again so the folder tabs and the Changes view show the result.
     */
    private final ExecutorService repoWrites =
            Threads.strand("repo-write");
    /** Set by {@link #close}: no process starts after it, so none outlives comando. */
    private volatile boolean closed;
    /** The folders the folder tabs have open: the poll reads these and no others. */
    private volatile List<FolderRoot> watchedFolders = List.of();
    /**
     * By folder name, the subfolders open in the folder tabs (absolute, normalized paths): a watched folder with an
     * entry is read only as deep as its tab shows it, one without whole.
     */
    private volatile Map<String, Set<String>> watchedOpen = Map.of();
    /** The repositories as last sent, null before the first send. Guarded by {@link #repoReading}. */
    private List<RepoStatus> sentRepos;
    /**
     * Every configured folder, whose repositories are read: the watched ones every poll, the others every
     * {@link #COLD_POLLS}.
     */
    private volatile List<FolderRoot> repoFolders = List.of();
    /** Whether the Changes view is open: then every folder's repository is read every poll. */
    private volatile boolean changesShown;
    /** Polls so far. Poll thread only. */
    private long polls;

    public ToolsAdapter(final IntentSink sink, final ConsoleRegistry consoles, final Supplier<ToolSettings> settings) {
        this(sink, consoles, settings, Trash.NONE);
    }

    public ToolsAdapter(final IntentSink sink, final ConsoleRegistry consoles, final Supplier<ToolSettings> settings,
                        final Trash trash) {
        this(sink, consoles, settings, trash, new Git());
    }

    /** With the git it runs; tests name one that is missing. */
    ToolsAdapter(final IntentSink sink, final ConsoleRegistry consoles, final Supplier<ToolSettings> settings,
                 final Trash trash, final Git git) {
        this(sink, consoles, settings, trash, git, new ConcurrentHashMap<>(), ConcurrentHashMap.newKeySet());
    }

    /** With what holds the runs under way; tests give ones that fail, or cancel a run, at a step of it. */
    ToolsAdapter(final IntentSink sink, final ConsoleRegistry consoles, final Supplier<ToolSettings> settings,
                 final Trash trash, final Git git, final Map<Long, Process> running, final Set<Long> active) {
        this.sink = sink;
        this.consoles = consoles;
        this.settings = settings;
        this.trash = trash;
        this.git = git;
        this.running = running;
        this.active = active;
    }

    @Override
    public void runGradle(final long runId, final String workDir, final String tasks) {
        active.add(runId);
        final Runnable runIt = () -> guarded(runId, () -> {
            final Console out = consoles.of(runId);
            final ToolSettings tools = settings.get();
            final Optional<Path> root = GradleBuild.root(Path.of(workDir));
            if (root.isEmpty()) {
                out.append("No gradlew at or above " + workDir + "\n");
                return new Intent.CommandFinished(runId, 2, 0L, false, ViewSpec.TreeNode.NONE, Map.of());
            }
            // the wall clock only to tell this run's report files by their time; the duration is monotonic
            final long startMillis = System.currentTimeMillis();
            final long startNanos = System.nanoTime();
            final int exit = run(runId, GradleBuild.command(root.get(), tasks, tools.gradleSerial()), root.get(), out,
                    tools);
            final TestReports reports = exit == Integer.MIN_VALUE ? TestReports.NONE
                    : TestReports.collect(root.get(), startMillis);
            return finished(runId, exit, startNanos, reports);
        });
        if (errands.start("gradle-" + runId, runIt) == null) {
            // closed: the run starts no process, and says so at once, here
            runIt.run();
        }
    }

    @Override
    public void cancelRun(final long runId) {
        cancelled.add(runId); // also before the process exists: the run stops it as soon as it starts
        // added, then active read; the run's end does the reverse (ended), so one of the two always takes the id out
        if (!active.contains(runId)) {
            cancelled.remove(runId);
            return;
        }
        final Process p = running.get(runId);
        if (p == null) {
            return;
        }
        final List<ProcessHandle> tree = terminate(p, false);
        errands.start("tool-kill-" + runId, () -> {
            try {
                Thread.sleep(KILL_AFTER_MILLIS);
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            forceRemaining(p, tree);
        });
    }

    @Override
    public void forgetRun(final long runId) {
        forgotten.add(runId);
        if (!active.contains(runId)) {
            forgotten.remove(runId);
            consoles.forget(runId);
        }
        // else the run's end releases the console (ended), so a view closed mid-run leaves nothing behind
    }

    /**
     * Reads {@code folders} now, off the caller's thread, and sends each tree even when it did not change: at once
     * leaving out what the last status of its repositories ignored, without waiting for git, then again when git
     * ignores other entries now.
     */
    @Override
    public void readFolders(final List<FolderRoot> folders) {
        final List<FolderRoot> copy = List.copyOf(folders);
        errands.start("folder-read", () -> {
            copy.forEach(f -> readFolder(f, Send.ALWAYS, FolderTree.WHOLE, () -> ignoredAsLastRead(f)));
            copy.forEach(f -> readFolder(f, Send.CHANGED, FolderTree.WHOLE));
        });
    }

    /** From now on the poll reads {@code folders} only, each whole; a folder newly watched is read at once. */
    @Override
    public void watchFolders(final List<FolderRoot> folders) {
        watchFolders(folders, Map.of());
    }

    /**
     * From now on the poll reads {@code folders} only, one with an entry in {@code open} as deep as the folder tabs
     * show it; a folder newly watched, or one whose open subfolders changed, is read at once. That first read does not
     * wait for git: it leaves out what the last status of its repositories ignored, and a read after the status is
     * taken sends the tree again when it differs.
     */
    @Override
    public void watchFolders(final List<FolderRoot> folders, final Map<String, List<String>> open) {
        final List<FolderRoot> before = watchedFolders;
        final Map<String, Set<String>> openBefore = watchedOpen;
        final Map<String, Set<String>> opened = new HashMap<>();
        open.forEach((name, paths) -> opened.put(name,
                paths.stream().map(p -> Path.of(p).toAbsolutePath().normalize().toString())
                .collect(Collectors.toUnmodifiableSet())));
        // the scope first: a poll that sees the new folders reads them as deep as asked
        watchedOpen = Map.copyOf(opened);
        watchedFolders = List.copyOf(folders);
        synchronized (sentFolders) {
            // a folder no longer watched sends at its next read whatever it holds: what was sent of it is not needed
            sentFolders.keySet().retainAll(watchedFolders);
        }
        final List<FolderRoot> added = folders.stream()
                .filter(f -> !before.contains(f) || !Objects.equals(openBefore.get(f.name()), opened.get(f.name())))
                .toList();
        if (!added.isEmpty()) {
            errands.start("folder-read", () -> {
                // the trees first: a status of a large repository takes seconds, and the folder opens meanwhile
                added.forEach(f -> readFolder(f, Send.ALWAYS, scope(f), () -> ignoredAsLastRead(f)));
                // then the repositories, for the colours, and the trees again: sent when git ignores other entries,
                // to a folder closed meanwhile too, whose tree the filter still searches
                readRepos(false, false);
                added.forEach(f -> readFolder(f, Send.CHANGED, scope(f)));
            });
        }
    }

    /**
     * Keeps the folder tabs in sync: every {@code every}, on a thread of its own, reads the repositories, then each
     * watched folder, and sends what changed: a tree when an entry was added, removed, renamed or resized. Folders that
     * are not open cost nothing. A poll that fails with an unchecked exception is logged and the next one still comes;
     * an {@link Error}, which may leave what was read half made, is logged and ends the polling.
     */
    public void pollFolders(final Duration every) {
        folderPoll.scheduleWithFixedDelay(() -> {
            try {
                readRepos(false, polls++ % COLD_POLLS == 0);
                watchedFolders.forEach(f -> readFolder(f, Send.CHANGED_WHILE_WATCHED, scope(f)));
            } catch (final RuntimeException e) {
                // a task that throws is never run again and says nothing: log and keep polling
                LOG.log(System.Logger.Level.WARNING, "cannot poll the folders [folders=" + watchedFolders.size() + ']',
                        e);
            } catch (final Error e) {
                LOG.log(System.Logger.Level.ERROR, "the folder poll failed and ends [folders=" + watchedFolders.size()
                        + ']', e);
                throw e;
            }
        }, every.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * From now on the poll reads the repositories of {@code folders}, often while {@code changesShown}; all are read at
     * once.
     */
    @Override
    public void watchRepos(final List<FolderRoot> folders, final boolean changesShown) {
        repoFolders = List.copyOf(folders);
        this.changesShown = changesShown;
        errands.start("repo-read", () -> readRepos(true, true));
    }

    /** Reads {@code change}'s two versions off the caller's thread and sends them. */
    @Override
    public void readChange(final String root, final RepoStatus.FileChange change, final ChangeAsk ask) {
        if (closed) {
            return;
        }
        try {
            changeReads.execute(() -> readChange(Path.of(root), change, ask));
        } catch (final RejectedExecutionException _) {
            // closing: nothing is shown any more
        }
    }

    @Override
    public void rollBack(final String root, final List<RepoStatus.FileChange> changes) {
        onRepository(() -> sink.dispatch(rollBack(Path.of(root).toAbsolutePath().normalize(), changes)));
    }

    @Override
    public void removeFiles(final String root, final List<String> paths) {
        onRepository(() -> sink.dispatch(remove(Path.of(root).toAbsolutePath().normalize(), paths)));
    }

    @Override
    public void unstage(final String root, final List<String> paths) {
        onRepository(() -> {
            final List<String> args = new ArrayList<>(List.of("restore", "--staged", "--"));
            args.addAll(paths);
            try {
                git(Path.of(root), args);
            } catch (final IOException e) {
                sink.dispatch(Intent.Notify.logged(LOG, Notice.Level.ERROR, "Cannot unstage " + String.join(", ", paths)
                        + ": " + e.getMessage(), e));
            }
        });
    }

    /**
     * Moves {@code paths} to the Trash, off the caller's thread, then takes each moved entry's own lines out of the
     * nearest listing file above it ({@link FolderRoot#listedIn}), and reads the open folders again. Never deletes for
     * good: without a Trash nothing moves. An entry inside another one asked for goes with it.
     */
    @Override
    public void deleteFiles(final FolderRoot folder, final List<String> paths) {
        final Path root = Path.of(folder.path()).toAbsolutePath().normalize();
        final List<Path> asked = paths.stream().map(p -> Path.of(p).toAbsolutePath().normalize()).distinct().toList();
        // only an entry that goes itself takes the ones inside it along: the folder, refused, takes nothing
        final List<Path> items = asked.stream().filter(p -> asked.stream()
                .noneMatch(o -> !o.equals(p) && p.startsWith(o) && o.startsWith(root) && !o.equals(root))).toList();
        errands.start("file-trash", () -> {
            trashing.lock();
            try {
                sink.dispatch(trash(folder, items));
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot move to the Trash [root=" + root + ", items="
                        + items.size() + ']', e);
                sink.dispatch(new Intent.Notify(Notice.Level.ERROR, "Cannot move to the Trash: " + e, false));
            } finally {
                trashing.unlock();
            }
            // the tab shows the change now rather than at the next poll
            watchedFolders.forEach(f -> readFolder(f, Send.ALWAYS, scope(f)));
        });
    }

    /**
     * Called at exit: stops the poll and the change reads, lets the repository writes asked for finish (at most
     * {@link #REPO_WRITES_DRAIN}), stops every git run, sends SIGTERM to every run's process tree and SIGKILL
     * {@link #KILL_AFTER_MILLIS} later, then closes the errands.
     */
    @Override
    public void close() {
        closed = true;
        ExecutorStop.now("tools", folderPoll, changeReads);
        // a git killed while it writes the index leaves index.lock behind, and the user's next git command fails
        ExecutorStop.drain("tools", REPO_WRITES_DRAIN, repoWrites);
        git.close();
        final Map<Process, List<ProcessHandle>> trees = new HashMap<>();
        for (final Process p : List.copyOf(running.values())) {
            trees.put(p, terminate(p, false));
        }
        final long deadlineNanos = System.nanoTime() + KILL_AFTER_MILLIS * 1_000_000L;
        for (final Map.Entry<Process, List<ProcessHandle>> e : trees.entrySet()) {
            try {
                e.getKey().waitFor(Math.max(0L, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            forceRemaining(e.getKey(), e.getValue());
        }
        // last: a run's errand ends once its process has, above
        errands.close();
    }

    /** The cancels held for runs that have not ended; for tests. */
    @TestOnly
    int cancelsHeld() {
        return cancelled.size();
    }

    /**
     * Takes each change back to {@code HEAD}: a version that differs from it goes to the Trash first, and nothing
     * happens to a file whose version cannot go there; a file {@code HEAD} does not have goes to the Trash and out of
     * the index; a renamed file's old path comes back. Answers the notice saying what came of it.
     */
    Intent.Notify rollBack(final Path root, final List<RepoStatus.FileChange> changes) {
        final List<String> failed = new ArrayList<>();
        int done = 0;
        int trashed = 0;
        String last = "";
        for (final RepoStatus.FileChange c : changes) {
            final Path file = inside(root, c.path());
            final String name = Path.of(c.path()).getFileName().toString();
            if (file == null) {
                failed.add(c.path() + ": not in the repository");
                continue;
            }
            try {
                final boolean there = Files.exists(file, LinkOption.NOFOLLOW_LINKS);
                int moved = there ? 1 : 0;
                switch (c.kind()) {
                    case UNTRACKED -> moved = trashUntracked(root, c.path());
                    case ADDED, COPIED -> {
                        if (there) {
                            toTrash(file);
                        }
                        git(root, List.of("rm", "--cached", "-q", "--ignore-unmatch", "--", c.path()));
                    }
                    case RENAMED -> {
                        if (there) {
                            toTrash(file);
                        }
                        git(root, List.of("rm", "--cached", "-q", "--ignore-unmatch", "--", c.path()));
                        git(root, List.of("restore", "--source=HEAD", "--staged", "--worktree", "--", c.from()));
                    }
                    default -> {
                        if (there) {
                            toTrash(file);
                        }
                        git(root, List.of("restore", "--source=HEAD", "--staged", "--worktree", "--", c.path()));
                    }
                }
                trashed += moved;
                done++;
                last = name;
            } catch (final IOException e) {
                failed.add(name + ": " + e.getMessage());
            }
        }
        final StringBuilder text = new StringBuilder(done == 0 ? "Nothing rolled back"
                : "Rolled back " + (done == 1 ? last : done + " files") + " to HEAD");
        if (trashed > 0) {
            text.append(trashed == 1 ? "; the version you had is in the Trash"
                    : "; the versions you had are in the Trash");
        }
        failed.forEach(f -> text.append("; ").append(f));
        return new Intent.Notify(failed.isEmpty() ? Notice.Level.INFO : Notice.Level.WARN, text.toString(), false);
    }

    /** Moves each file to the Trash; one {@code HEAD} does not have also leaves the index. Answers what came of it. */
    Intent.Notify remove(final Path root, final List<String> paths) {
        final List<String> failed = new ArrayList<>();
        int done = 0;
        String last = "";
        for (final String p : paths) {
            final Path file = inside(root, p);
            final String name = Path.of(p).getFileName().toString();
            if (file == null || !Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                failed.add(name + (file == null ? ": not in the repository" : ": no such file"));
                continue;
            }
            try {
                trashUntracked(root, p);
                if (git.run(root, List.of("cat-file", "-e", "HEAD:" + p)).exit() != 0) {
                    git(root, List.of("rm", "--cached", "-q", "--ignore-unmatch", "--", p));
                }
                done++;
                last = name;
            } catch (final IOException e) {
                failed.add(name + ": " + e.getMessage());
            }
        }
        final StringBuilder text = new StringBuilder(done == 0 ? "Nothing moved to the Trash"
                : "Moved " + (done == 1 ? last : done + " files") + " to the Trash");
        failed.forEach(f -> text.append("; ").append(f));
        return new Intent.Notify(failed.isEmpty() ? Notice.Level.INFO : Notice.Level.WARN, text.toString(), false);
    }

    private static int waitQuietly(final Process p) {
        try {
            return p.waitFor();
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    /**
     * Sends SIGTERM (or SIGKILL with {@code force}) to the process and its descendants; returns the
     * descendants it found, so a later pass can reach those the process's exit re-parented.
     */
    private static List<ProcessHandle> terminate(final Process p, final boolean force) {
        final List<ProcessHandle> tree = Processes.descendants(p.toHandle());
        for (final ProcessHandle h : tree) {
            if (force) {
                h.destroyForcibly();
            } else {
                h.destroy();
            }
        }
        if (force) {
            p.destroyForcibly();
        } else {
            p.destroy();
        }
        return tree;
    }

    /**
     * SIGKILL to whatever of the run's process tree is still alive: a child that ignores SIGTERM, or one forked late.
     */
    private static void forceRemaining(final Process p, final List<ProcessHandle> tree) {
        for (final ProcessHandle h : tree) {
            if (h.isAlive()) {
                h.destroyForcibly();
            }
        }
        if (p.isAlive()) {
            terminate(p, true);
        }
    }

    /** Whether an entry under {@code top} is one of {@code ignored}; none is when {@code top} itself is ignored. */
    private static Predicate<Path> leftOut(final Path top, final Set<Path> ignored) {
        for (Path p = top; p != null; p = p.getParent()) {
            if (ignored.contains(p)) {
                return _ -> false;
            }
        }
        return ignored.isEmpty() ? _ -> false : p -> ignored.contains(p.toAbsolutePath().normalize());
    }

    /** {@code relative} under {@code root}, or null when it is the root itself or leaves it. */
    private static Path inside(final Path root, final String relative) {
        final Path p = root.resolve(relative).normalize();
        return p.startsWith(root) && !p.equals(root) ? p : null;
    }

    /**
     * The listing file nearest {@code item}: in its folder or one above it, up to the configured folder; empty when
     * none.
     */
    private static Optional<Path> listing(final FolderRoot folder, final Path root, final Path item) {
        if (folder.listedIn().isEmpty()) {
            return Optional.empty();
        }
        for (Path dir = item.getParent(); dir != null && dir.startsWith(root); dir = dir.getParent()) {
            final Path candidate = dir.resolve(folder.listedIn());
            if (Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    /**
     * Runs a run's body and sends the {@link Intent.CommandFinished} it answers; one with exit code -1 when the body
     * throws, so the run is told as finished once, whatever happens. An {@link Error} is logged and thrown on.
     */
    private void guarded(final long runId, final Supplier<Intent.CommandFinished> body) {
        Intent.CommandFinished end =
                new Intent.CommandFinished(runId, -1, 0L, false, ViewSpec.TreeNode.NONE, Map.of());
        try {
            end = body.get();
        } catch (final RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "tool run failed [run=" + runId + ']', e);
            consoles.of(runId).append("\n" + e.getMessage() + "\n");
        } catch (final Error e) {
            LOG.log(System.Logger.Level.ERROR, "tool run failed with an error [run=" + runId + ']', e);
            consoles.of(runId).append("\n" + e + "\n");
            throw e;
        } finally {
            ended(runId);
            sink.dispatch(end);
        }
    }

    /**
     * Runs {@code cmd}, copying its output; returns the exit code, {@link Integer#MIN_VALUE} when it did not
     * start. Output is copied on a thread of its own. A child that outlives the process (forked while it was
     * being stopped, or re-parented) can hold the output pipe open; the run then stops waiting for output
     * {@link #DRAIN_MILLIS} after the process exits, instead of waiting for that child. A run that fails once its
     * process has started stops that process.
     */
    private int run(final long runId, final List<String> cmd, final Path dir, final Console out,
                    final ToolSettings tools) {
        out.append("$ " + String.join(" ", cmd) + "\n");
        final ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        pb.environment().putIfAbsent("JAVA_HOME", tools.javaHome());
        if (closed) {
            out.append("Not started: comando is closing\n");
            return Integer.MIN_VALUE;
        }
        final Output output = new Output(out);
        Process p;
        try {
            p = pb.start();
        } catch (final IOException e) {
            out.append("Cannot start: " + e.getMessage() + "\n");
            return Integer.MIN_VALUE;
        }
        try {
            running.put(runId, p);
            if (cancelled.contains(runId) || closed) {
                cancelRun(runId); // the stop, or comando's close, came while the process was starting
            }
            final Thread reader = Threads.fork("tool-output-" + runId, () -> output.copy(p));
            p.getOutputStream().close();
            final int exit = p.waitFor();
            if (!reader.join(Duration.ofMillis(DRAIN_MILLIS))) {
                output.close("\nA child process still holds the output open; stopped reading it.\n");
            } else {
                output.close(null);
            }
            return exit;
        } catch (final IOException e) {
            output.close("\nOutput ended: " + e.getMessage() + "\n");
            return waitQuietly(p);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            terminate(p, true);
            output.close(null);
            return -1;
        } catch (final RuntimeException | Error e) {
            // the run is told as finished: nothing waits for its process, nor could stop it, nor reads its output
            output.close(null);
            terminate(p, true);
            throw e;
        } finally {
            running.remove(runId);
        }
    }

    /** Says in the run's console how it ended, and answers the intent that tells it. */
    private Intent.CommandFinished finished(
            final long runId,
            final int exit,
            final long startNanos,
            final TestReports reports
    ) {
        final boolean wasCancelled = cancelled.contains(runId);
        final long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        final Console console = consoles.of(runId);
        console.seal();
        console.append(wasCancelled ? "\nStopped.\n" : "\nExit code " + exit + " after " + millis / 1000.0 + " s\n");
        return new Intent.CommandFinished(runId, exit, millis, wasCancelled, reports.tree(), reports.failures());
    }

    /** Lets go of what is held for a run; {@link #active} first, which a late cancel or forget reads after it adds. */
    private void ended(final long runId) {
        active.remove(runId);
        cancelled.remove(runId);
        if (forgotten.remove(runId)) {
            consoles.forget(runId);
        }
    }

    /** Which subfolders of the watched {@code folder} are read: those open in the folder tabs, or every one. */
    private Predicate<Path> scope(final FolderRoot folder) {
        final Set<String> open = watchedOpen.get(folder.name());
        return open == null ? FolderTree.WHOLE : dir -> open.contains(dir.toAbsolutePath().normalize().toString());
    }

    /**
     * Reads {@code folder}, as deep as {@code open} asks, and sends its tree as {@code send} says. A folder that cannot
     * be read becomes a tree that says so, logged once per change rather than at every read. The read takes a ticket
     * first: when a newer read of the same folder has already sent, this one sends nothing; nor does a poll's read of
     * a folder closed or edited since the poll began.
     */
    private void readFolder(final FolderRoot folder, final Send send, final Predicate<Path> open) {
        readFolder(folder, send, open, () -> ignoredIn(folder));
    }

    /**
     * {@link #readFolder(FolderRoot, Send, Predicate)} leaving out the entries the predicate {@code ignored} gives
     * accepts; it is asked for after the ticket is taken.
     */
    private void readFolder(
            final FolderRoot folder,
            final Send send,
            final Predicate<Path> open,
            final Supplier<Predicate<Path>> ignored
    ) {
        final long ticket = readTickets.incrementAndGet();
        ViewSpec.TreeNode tree;
        try {
            tree = FolderTree.tree(folder, Files::list, ignored.get(), open);
        } catch (final IOException | RuntimeException e) {
            tree = FolderTree.unreadable(folder, e);
        }
        synchronized (sentFolders) {
            final Sent before = sentFolders.get(folder);
            if (before != null && before.ticket() > ticket) {
                return;
            }
            if (send == Send.CHANGED_WHILE_WATCHED && !watchedFolders.contains(folder)) {
                // a poll that began before the folder was closed or edited: what it read is no longer asked for
                return;
            }
            if (send != Send.ALWAYS && before != null && before.tree().equals(tree)) {
                // nothing is sent, so an older read that must send still may
                return;
            }
            sentFolders.put(folder, new Sent(ticket, tree));
            if (FolderTree.isUnreadable(tree) && (before == null || !before.tree().equals(tree))) {
                LOG.log(System.Logger.Level.WARNING, "cannot read the folder [name=" + folder.name() + ", path="
                        + folder.path() + ", reason=" + tree.children().getFirst().label() + ']');
            }
            // under the lock, so two sends of one folder reach the state loop in the order their reads were ticketed
            sink.dispatch(new Intent.FolderLoaded(folder, tree));
        }
    }

    /**
     * Reads the repositories of every configured folder and sends them when any changed since the last send, or always
     * when {@code force}. Those of the watched folders, and every one while the Changes view is open, are read now; the
     * others when {@code all}, or when never read, else they keep their last read. Unless {@code force}, a repository
     * also keeps its last read for {@link #BACKOFF} times as long as that read took.
     */
    private void readRepos(final boolean force, final boolean all) {
        repoReading.lock();
        try {
            if (closed) {
                return;
            }
            // the folders as they are now, under the lock: a read that waited never sends a set older than one sent
            final List<Path> roots = new ArrayList<>();
            final Set<FolderRoot> folders = new LinkedHashSet<>(repoFolders);
            folders.addAll(watchedFolders);
            for (final FolderRoot f : folders) {
                for (final Path r : Git.repos(Path.of(f.path()))) {
                    if (!roots.contains(r)) {
                        roots.add(r);
                    }
                }
            }
            final Set<Path> hot = new HashSet<>();
            for (final FolderRoot f : changesShown ? folders : new LinkedHashSet<>(watchedFolders)) {
                hot.addAll(Git.repos(Path.of(f.path())));
            }
            repoReads.keySet().retainAll(roots);
            final List<RepoStatus> statuses = new ArrayList<>(roots.size());
            for (final Path r : roots) {
                RepoRead read = repoReads.get(r);
                if (read == null || (all || hot.contains(r)) && (force || !read.serves(System.nanoTime(), 0))) {
                    read = readStatus(r);
                    repoReads.put(r, read);
                }
                statuses.add(read.read().status());
            }
            if (force || !statuses.equals(sentRepos)) {
                sentRepos = List.copyOf(statuses);
                // under the lock, so sends reach the state loop in the order they were read
                sink.dispatch(new Intent.ReposLoaded(sentRepos));
            }
        } finally {
            repoReading.unlock();
        }
    }

    /** Reads the status of the repository at {@code root}, timing it. Under {@link #repoReading}. */
    private RepoRead readStatus(final Path root) {
        final long startNanos = System.nanoTime();
        final Git.Read read = git.status(root);
        final long endNanos = System.nanoTime();
        return new RepoRead(read, endNanos, endNanos - startNanos);
    }

    /**
     * The entries git ignores in the repositories {@code folder} belongs to, which its tree leaves out: from a read of
     * the last {@link #REPO_FRESH_MILLIS}, or of {@link #BACKOFF} times as long as it took, else from one made now. A
     * folder git ignores as a whole (one inside a build folder, say) leaves nothing out: the user asked for it.
     */
    private Predicate<Path> ignoredIn(final FolderRoot folder) {
        final Path top = Path.of(folder.path()).toAbsolutePath().normalize();
        final List<Path> roots = Git.repos(top);
        if (roots.isEmpty()) {
            return _ -> false;
        }
        final Set<Path> ignored = new HashSet<>();
        repoReading.lock();
        try {
            for (final Path r : roots) {
                RepoRead read = repoReads.get(r);
                if (read == null || !read.serves(System.nanoTime(), REPO_FRESH_MILLIS)) {
                    if (closed) {
                        break;
                    }
                    read = readStatus(r);
                    repoReads.put(r, read);
                }
                ignored.addAll(read.read().ignored());
            }
        } finally {
            repoReading.unlock();
        }
        return leftOut(top, ignored);
    }

    /**
     * {@link #ignoredIn} from the reads there are, however old, running no git and waiting for none: nothing is left
     * out of a repository never read.
     */
    private Predicate<Path> ignoredAsLastRead(final FolderRoot folder) {
        final Path top = Path.of(folder.path()).toAbsolutePath().normalize();
        final Set<Path> ignored = new HashSet<>();
        for (final Path r : Git.repos(top)) {
            final RepoRead read = repoReads.get(r);
            if (read != null) {
                ignored.addAll(read.read().ignored());
            }
        }
        return leftOut(top, ignored);
    }

    private void readChange(final Path root, final RepoStatus.FileChange change, final ChangeAsk ask) {
        ChangeTexts texts;
        try {
            texts = git.texts(root, change);
        } catch (final RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot read a change [path=" + change.path() + ']', e);
            texts = ChangeTexts.noted(root.toString(), change, "cannot be read: " + e.getMessage());
        }
        sink.dispatch(new Intent.ChangeRead(texts, ask));
    }

    private void onRepository(final Runnable work) {
        if (closed) {
            return;
        }
        try {
            repoWrites.execute(() -> {
                try {
                    work.run();
                } catch (final RuntimeException e) {
                    sink.dispatch(Intent.Notify.logged(LOG, Notice.Level.ERROR, "Git failed: " + e.getMessage(), e));
                } finally {
                    readRepos(true, true);
                }
            });
        } catch (final RejectedExecutionException _) {
            // closing: nothing more is changed
        }
    }

    /**
     * What goes to the Trash for {@code relative}: itself, or for a folder git does not track ({@code notes/}, as
     * the status lists it) the files git lists as untracked inside it, so the ignored files it holds
     * ({@code .env}, {@code .venv/}) stay where they are. Throws when git cannot list them.
     */
    private List<Path> untrackedFiles(final Path root, final String relative) throws IOException {
        if (!relative.endsWith("/")) {
            return List.of(root.resolve(relative).normalize());
        }
        final Git.Run r = git.run(root, List.of("ls-files", "--others", "--exclude-standard", "-z", "--", relative));
        if (r.exit() != 0 || r.cut()) {
            throw new IOException("cannot list the untracked files [folder=" + relative + ", exit=" + r.exit() + ']');
        }
        final List<Path> files = new ArrayList<>();
        for (final String f : new String(r.out(), StandardCharsets.UTF_8).split("\0")) {
            final Path p = f.isEmpty() ? null : inside(root, f);
            if (p != null) {
                files.add(p);
            }
        }
        return files;
    }

    /**
     * Moves {@link #untrackedFiles} of {@code relative} to the Trash and answers how many went; throws when there
     * was none to move (a folder whose untracked files went meanwhile), so no notice says a move happened.
     */
    private int trashUntracked(final Path root, final String relative) throws IOException {
        final List<Path> files = untrackedFiles(root, relative);
        if (files.isEmpty()) {
            throw new IOException("nothing untracked is left in it");
        }
        for (final Path f : files) {
            toTrash(f);
        }
        return files.size();
    }

    /** Moves {@code file} to the Trash; throws, leaving it in place, when the desktop has none. */
    private void toTrash(final Path file) throws IOException {
        if (!trash.moveToTrash(file)) {
            throw new IOException("this desktop has no Trash; left as it is");
        }
    }

    /** Runs git in {@code root}; throws with git's own words when it fails or takes too long. */
    private void git(final Path root, final List<String> args) throws IOException {
        final Git.Run r = git.run(root, args);
        if (r.exit() != 0) {
            throw new IOException(r.exit() < 0 ? "git took too long" : r.err().isBlank() ? "git exited with " + r.exit()
                    : r.err().strip());
        }
    }

    /** Moves {@code items}, then edits their listing files; answers the notice that says what came of it. */
    private Intent.Notify trash(final FolderRoot folder, final List<Path> items) {
        final Path root = Path.of(folder.path()).toAbsolutePath().normalize();
        final List<String> failed = new ArrayList<>();
        // each listing file with the entries it loses, relative to its folder, a folder's with a trailing slash
        final Map<Path, List<String>> listed = new LinkedHashMap<>();
        // each entry's listing, found before anything moves: a listing that goes in the same batch is not replaced by
        // one above it
        final Map<Path, Optional<Path>> listings = new HashMap<>();
        items.forEach(item -> listings.put(item, listing(folder, root, item)));
        int moved = 0;
        String last = "";
        for (int at = 0; at < items.size(); at++) {
            final Path item = items.get(at);
            final String name = item.getFileName() == null ? item.toString() : item.getFileName().toString();
            if (!folder.deletable() || !item.startsWith(root) || item.equals(root)) {
                failed.add(name + ": not an entry of folder " + folder.name() + " that goes to the Trash");
                continue;
            }
            if (!Files.exists(item, LinkOption.NOFOLLOW_LINKS)) {
                failed.add(name + ": no such file or folder");
                continue;
            }
            final boolean dir = Files.isDirectory(item, LinkOption.NOFOLLOW_LINKS);
            try {
                if (!trash.moveToTrash(item)) {
                    final int left = items.size() - at - 1;
                    failed.add(name + ": this desktop has no Trash"
                            + (left == 0 ? "" : "; " + left + " more left in place"));
                    break;
                }
            } catch (final IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot move to the Trash [item=" + item + ']', e);
                failed.add(name + ": " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                continue;
            }
            moved++;
            last = name;
            listings.get(item).ifPresent(l -> listed.computeIfAbsent(l, _ -> new ArrayList<>())
                    .add(l.getParent().relativize(item).toString().replace('\\', '/') + (dir ? "/" : "")));
        }
        final StringBuilder text = new StringBuilder(moved == 0 ? "Nothing moved to the Trash"
                : "Moved " + (moved == 1 ? last : moved + " entries") + " to the Trash");
        final List<String> unlisted = new ArrayList<>();
        for (final Map.Entry<Path, List<String>> e : listed.entrySet()) {
            final String where = root.relativize(e.getKey()).toString();
            if (!Files.isRegularFile(e.getKey(), LinkOption.NOFOLLOW_LINKS)) {
                // the listing file went to the Trash too, after the entry it lists
                continue;
            }
            try {
                final ListingLines.Result r = ListingLines.without(Mapped.text(e.getKey()), e.getValue());
                if (r.removed() > 0) {
                    AtomicFiles.writeString(e.getKey(), r.text());
                    text.append("; ").append(r.removed()).append(r.removed() == 1 ? " line" : " lines")
                            .append(" out of ").append(where);
                }
                if (!r.mentions().isEmpty()) {
                    text.append("; still named in ").append(where)
                            .append(r.mentions().size() == 1 ? " at line " : " at lines ")
                            .append(String.join(", ", r.mentions().stream().map(String::valueOf).toList()));
                }
            } catch (final IOException | RuntimeException ex) {
                LOG.log(System.Logger.Level.WARNING, "cannot update [key=" + e.getKey() + ']', ex);
                unlisted.add(where + " not updated: "
                        + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
            }
        }
        if (!failed.isEmpty()) {
            text.append("; cannot move ").append(String.join("; ", failed));
        }
        unlisted.forEach(u -> text.append("; ").append(u));
        return new Intent.Notify(failed.isEmpty() && unlisted.isEmpty() ? Notice.Level.INFO : Notice.Level.ERROR,
                text.toString(), false);
    }

    /** Moves a file or a folder to the desktop's Trash; false when the desktop has none. */
    @FunctionalInterface
    public interface Trash {
        /** A desktop without a Trash, as in tests and on a server. */
        Trash NONE = _ -> false;

        boolean moveToTrash(Path file) throws IOException;
    }

    /**
     * The copy of one run's output into its console. The reader appends only while the output is open,
     * under the lock, so after {@link #close} nothing more reaches the console and the closing line is last.
     */
    private static final class Output {
        private final Console out;
        private boolean open = true; // guarded by this

        Output(final Console out) {
            this.out = out;
        }

        void copy(final Process p) {
            try (final Reader r = new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)) {
                final char[] buf = new char[8192];
                for (int n; (n = r.read(buf)) >= 0; ) {
                    synchronized (this) {
                        if (!open) {
                            return;
                        }
                        out.append(new String(buf, 0, n));
                    }
                }
            } catch (final IOException e) {
                synchronized (this) {
                    if (open) {
                        out.append("\nOutput ended: " + e.getMessage() + "\n");
                    }
                }
            }
        }

        synchronized void close(final String last) {
            final boolean wasOpen = open;
            open = false; // first: an append can throw, from who shows the console
            if (wasOpen && last != null) {
                out.append(last);
            }
        }
    }

    /** A folder's tree as last sent, and the ticket of the read that produced it. */
    private record Sent(long ticket, ViewSpec.TreeNode tree) {
    }

    /** When a folder's read sends its tree. */
    private enum Send {
        /** Whatever it holds. */
        ALWAYS,
        /** When it differs from the tree sent last. */
        CHANGED,
        /** When it differs from the tree sent last and the folder is still watched: a poll's read. */
        CHANGED_WHILE_WATCHED
    }

    /** A status read, when it ended and how long it took, both from {@link System#nanoTime()}. */
    private record RepoRead(Git.Read read, long endedNanos, long tookNanos) {

        /**
         * Whether this read still serves at {@code nowNanos} instead of running git again: for {@code freshMillis}, and
         * for {@link #BACKOFF} times as long as it took.
         */
        boolean serves(final long nowNanos, final long freshMillis) {
            return nowNanos - endedNanos < Math.max(TimeUnit.MILLISECONDS.toNanos(freshMillis), BACKOFF * tookNanos);
        }
    }
}
