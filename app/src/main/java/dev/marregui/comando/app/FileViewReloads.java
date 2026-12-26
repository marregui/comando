package dev.marregui.comando.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.ExecutorStop;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ViewState;
import dev.marregui.comando.core.view.FileView;
import dev.marregui.comando.core.view.ViewSpec;

/**
 * Keeps the file views in step with their files: every {@link #EVERY} the file of each view that shows one (a Markdown
 * or text view read from its file) is looked at, its size, modification time and identity; a file that changed and
 * then held still for one look (or kept changing for {@link #MOST_LOOKS}) is read again and its view's content replaced
 * where it is, pinned or not, so an
 * atomic replace, or a write in a few steps, reloads the view once. What is read is compared with what the view shows,
 * never with a stamp alone: a view first seen, or whose content changed since the last look, has its file read and
 * compared at the next look, so a change between the read that opened it and that look still shows. A file gone, or
 * caught holding bytes that are no text, leaves the view showing what it last read, still followed; a view closed is
 * no longer followed. Runs on a strand of its own.
 */
final class FileViewReloads implements AutoCloseable {

    /**
     * How often the files are looked at: a change waits one look to settle, so a view shows it within half a second,
     * inside the second Miguel asked for (2026-12-11).
     */
    static final Duration EVERY = Duration.ofMillis(250);
    /**
     * The looks a change that never holds still waits before it is read anyway: three looks, 750 ms, keep a file
     * written continuously inside the second Miguel asked for (2026-12-11).
     */
    static final int MOST_LOOKS = 3;
    private static final System.Logger LOG = System.getLogger(FileViewReloads.class.getName());

    private final IntentSink intents;
    private final Supplier<AppState> state;
    private final ScheduledExecutorService strand = Threads.timedStrand("file-view-reloads");
    /** What each followed view showed and its file's stamps, by view id; the strand's own. */
    private final Map<Long, Followed> followed = new HashMap<>();

    FileViewReloads(final IntentSink intents, final Supplier<AppState> state) {
        this.intents = intents;
        this.state = state;
    }

    @Override
    public void close() {
        ExecutorStop.now("file-view-reloads", strand);
    }

    /** Starts looking at the files every {@link #EVERY}. */
    void start() {
        strand.scheduleWithFixedDelay(Periodic.guarded("file-view-reloads", this::tick), EVERY.toMillis(),
                EVERY.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** One look at every followed file, as the strand takes each {@link #EVERY}; the strand's alone once started. */
    void tick() {
        final Set<Long> shown = new HashSet<>();
        for (final ViewState v : state.get().views()) {
            final Path file = file(v.spec());
            if (file == null) {
                continue;
            }
            shown.add(v.id());
            final Stamp now = stamp(file);
            final Followed f = followed.get(v.id());
            if (f == null || !f.spec.equals(v.spec())) {
                // first seen, or its content changed by other means since: the file may have changed after it was read
                // and before this look, so no stamp is trusted until the file, read again, was compared with the view
                followed.put(v.id(), new Followed(v.spec(), null, now));
            } else if (now == null || now.equals(f.seen)) {
                // unchanged, or gone: the view keeps what it shows
                f.pending = null;
                f.looks = 0;
            } else if (!now.equals(f.pending)) {
                // changed: read once it holds still for one look, or at the MOST_LOOKS-th look of a file that never
                // holds still (a log written faster than every look), so the view still shows it within the second
                f.pending = now;
                if (++f.looks >= MOST_LOOKS) {
                    reload(v, file, now);
                }
            } else {
                reload(v, file, now);
            }
        }
        followed.keySet().retainAll(shown);
    }

    /** The file a view shows and follows, null for a view of no file. */
    private static Path file(final ViewSpec spec) {
        return switch (spec) {
            case ViewSpec.Markdown m -> m.file().isEmpty() ? null : Path.of(m.file());
            case ViewSpec.Text t -> t.file() ? Path.of(t.path()) : null;
            case ViewSpec.Table _, ViewSpec.Plot _, ViewSpec.Diff _, ViewSpec.Video _, ViewSpec.Tree _,
                 ViewSpec.Changes _, ViewSpec.Search _, ViewSpec.Deliverables _, ViewSpec.Console _,
                 ViewSpec.Agent _ -> null;
        };
    }

    /** {@code spec} as a read of its file gives it, so what a view shows compares with the file read again. */
    private static ViewSpec opened(final ViewSpec spec) {
        return spec instanceof ViewSpec.Text(final String path, final String text, final String syntax, final int line,
                final boolean file, final boolean reread) && reread
                ? new ViewSpec.Text(path, text, syntax, line, file) : spec;
    }

    /** The file's stamp, null when it is gone or cannot be read. */
    private static Stamp stamp(final Path file) {
        try {
            final BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class);
            return new Stamp(a.size(), a.lastModifiedTime(), a.fileKey());
        } catch (final NoSuchFileException _) {
            return null;
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "cannot read a followed file's attributes [file=" + file + ", cause="
                    + e.getMessage() + ']');
            return null;
        }
    }

    private void reload(final ViewState v, final Path file, final Stamp now) {
        final int line = v.spec() instanceof ViewSpec.Text t ? t.line() : 0;
        try {
            final FileView read = FileView.read(file, line);
            if (read.binary()) {
                // a file caught holding bytes that are no text yet: the view keeps the text it shows and still follows
                // the file, which reloads once it reads as text again
                followed.put(v.id(), new Followed(v.spec(), now, null));
                return;
            }
            final ViewSpec fresh = read.spec();
            if (fresh.equals(opened(v.spec()))) {
                followed.put(v.id(), new Followed(v.spec(), now, null));
                return;
            }
            // a text read again keeps its reader where it was; one opened anew goes to its line
            final ViewSpec after = fresh instanceof ViewSpec.Text(final String path, final String text,
                    final String syntax, final int at, final boolean follows, final boolean _)
                    ? new ViewSpec.Text(path, text, syntax, at, follows, true) : fresh;
            followed.put(v.id(), new Followed(after, now, null));
            intents.dispatch(new Intent.ReloadView(v.id(), v.spec(), after));
        } catch (final IOException e) {
            // the view keeps what it shows; the next change is read again
            followed.put(v.id(), new Followed(v.spec(), now, null));
            LOG.log(System.Logger.Level.DEBUG, "cannot read a followed file again [file=" + file + ", cause="
                    + e.getMessage() + ']');
        }
    }

    /** A file's size, modification time and identity: an atomic replace changes the last. */
    private record Stamp(long size, FileTime modified, Object key) {
    }

    /**
     * What a view showed when last followed, its file's stamp when last read for it (null until it was), a newer
     * stamp waiting to hold still, and the looks it has waited.
     */
    private static final class Followed {
        final ViewSpec spec;
        final Stamp seen;
        Stamp pending;
        int looks;

        Followed(final ViewSpec spec, final Stamp seen, final Stamp pending) {
            this.spec = spec;
            this.seen = seen;
            this.pending = pending;
        }
    }
}
