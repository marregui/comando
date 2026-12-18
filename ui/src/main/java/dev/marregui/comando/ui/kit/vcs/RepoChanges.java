package dev.marregui.comando.ui.kit.vcs;

import java.awt.Color;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * The watched git repositories as last read, on the EDT: what the Changes view lists and what the folder tabs (Kit,
 * Brain) colour. Looked up by absolute path, a file gives how it changed and a folder whether it holds a
 * change; listeners hear of every new read that differs from the one before. git lists a folder it does not track as
 * one entry ({@code notes/}), so everything inside such a folder reads as untracked too.
 */
public final class RepoChanges {

    private List<RepoStatus> repos = List.of();
    private Map<Path, RepoStatus.Kind> files = Map.of();
    private Set<Path> folders = Set.of();
    private Set<Path> untrackedFolders = Set.of();
    private Map<Path, RepoStatus> roots = Map.of();
    private final List<Runnable> listeners = new ArrayList<>();

    /** The repositories as read; listeners hear of it when it differs from what was shown. */
    public void set(final List<RepoStatus> next) {
        if (next.equals(repos)) {
            return;
        }
        repos = List.copyOf(next);
        final Map<Path, RepoStatus.Kind> f = new HashMap<>();
        final Set<Path> d = new HashSet<>();
        final Set<Path> u = new HashSet<>();
        final Map<Path, RepoStatus> top = new HashMap<>();
        for (final RepoStatus r : repos) {
            final Path root = Path.of(r.root());
            top.put(root.toAbsolutePath().normalize(), r);
            for (final RepoStatus.FileChange c : r.changes()) {
                final Path file = root.resolve(c.path()).normalize();
                f.put(file, c.kind());
                if (c.kind() == RepoStatus.Kind.UNTRACKED && c.path().endsWith("/")) {
                    u.add(file);
                }
                for (Path p = file.getParent(); p != null && p.startsWith(root); p = p.getParent()) {
                    if (!d.add(p)) {
                        break;
                    }
                }
            }
        }
        files = f;
        folders = d;
        untrackedFolders = u;
        roots = top;
        for (final Runnable l : List.copyOf(listeners)) {
            l.run();
        }
    }

    public List<RepoStatus> repos() {
        return repos;
    }

    /**
     * How the file at {@code path} differs from {@code HEAD}; empty when it does not or is in no watched repository.
     * A path inside an untracked folder, or that folder itself, is untracked.
     */
    public Optional<RepoStatus.Kind> of(final Path path) {
        final Path p = path.toAbsolutePath().normalize();
        final RepoStatus.Kind kind = files.get(p);
        return kind != null || !insideUntracked(p) ? Optional.ofNullable(kind) : Optional.of(RepoStatus.Kind.UNTRACKED);
    }

    /** Whether the folder at {@code path} holds a changed or untracked file at any depth. */
    public boolean holdsChanges(final Path path) {
        final Path p = path.toAbsolutePath().normalize();
        return folders.contains(p) || insideUntracked(p);
    }

    /**
     * Whether {@code p}, absolute and normal, is an untracked folder or lies inside one; a watched repository nested
     * on the way up answers for its own files, though the outer one lists its folder as untracked.
     */
    private boolean insideUntracked(final Path p) {
        if (untrackedFolders.isEmpty()) {
            return false;
        }
        for (Path q = p; q != null; q = q.getParent()) {
            if (roots.containsKey(q)) {
                return false;
            }
            if (untrackedFolders.contains(q)) {
                return true;
            }
        }
        return false;
    }

    /** The repository whose top folder is {@code path}; empty when it is no watched repository's root. */
    public Optional<RepoStatus> repoAt(final Path path) {
        return Optional.ofNullable(roots.get(path.toAbsolutePath().normalize()));
    }

    /** The repository holding {@code path}, its top folder or anything under it; the innermost when nested. */
    public Optional<RepoStatus> repoOf(final Path path) {
        for (Path p = path.toAbsolutePath().normalize(); p != null; p = p.getParent()) {
            final RepoStatus r = roots.get(p);
            if (r != null) {
                return Optional.of(r);
            }
        }
        return Optional.empty();
    }

    /**
     * The changes of {@code repo} inside {@code folder}, a path relative to its top folder; all of them when empty. A
     * folder inside one git does not track has that folder's entry ({@code notes/}), the change that holds it.
     */
    public static List<RepoStatus.FileChange> changesIn(final RepoStatus repo, final String folder) {
        if (folder.isEmpty()) {
            return repo.changes();
        }
        final String prefix = folder.endsWith("/") ? folder : folder + "/";
        return repo.changes().stream()
                .filter(c -> c.path().startsWith(prefix) || c.path().endsWith("/") && prefix.startsWith(c.path()))
                .toList();
    }

    /** Calls {@code listener} after each read that changed something; the returned action removes it. */
    public Runnable listen(final Runnable listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    /** The colour a file's name takes for how it changed. */
    public static Color color(final RepoStatus.Kind kind) {
        return switch (kind) {
            case MODIFIED, RENAMED, COPIED -> Theme.VCS_MODIFIED;
            case ADDED -> Theme.VCS_ADDED;
            case DELETED -> Theme.VCS_DELETED;
            case UNTRACKED -> Theme.tint().body;
            case CONFLICTED -> Theme.VCS_CONFLICTED;
        };
    }

    /** What a change is called, in a tooltip or a title. */
    public static String describe(final RepoStatus.Kind kind) {
        return switch (kind) {
            case MODIFIED -> "modified";
            case ADDED -> "added";
            case DELETED -> "deleted";
            case RENAMED -> "renamed";
            case COPIED -> "copied";
            case UNTRACKED -> "untracked";
            case CONFLICTED -> "in conflict";
        };
    }
}
