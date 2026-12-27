package dev.marregui.comando.ui.widgets.changes;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.ui.kit.async.Edt;

/**
 * Holds a rollback or a removal of files until the comparison's writes of them have ended: one that reaches the disk
 * later would bring the file back. A write that does not end in time lets nothing follow, now or later, and holds its
 * file until it ends: the user is told, then and when it ends. Unlike {@link PendingWrites}, it knows a write whose
 * edits were dropped: the disk does not forget it. A folder asked for stands for every file inside it. EDT only; the
 * writes may answer on any thread.
 */
final class WriteGate {

    private static final System.Logger LOG = System.getLogger(WriteGate.class.getName());

    private final IntentSink intents;
    private final Duration bound;
    /**
     * By file, what ends once every write of it begun so far has, with null when the newest was written, else with why
     * not. Kept once ended, one for each file edited.
     */
    private final Map<Path, CompletableFuture<String>> writes = new HashMap<>();
    /**
     * The files and folders a rollback or a removal waits for, and the files one gave up on; another of them, or of
     * what lies inside or around them, is refused until their writes end.
     */
    private final Set<Path> held = new HashSet<>();

    /** {@code bound}: how long a rollback or a removal waits. */
    WriteGate(final IntentSink intents, final Duration bound) {
        this.intents = intents;
        this.bound = bound;
    }

    /**
     * Counts a write of {@code file}, just started. {@code answer} completes, never with an exception, with null once
     * written, else with why not.
     */
    void began(final Path file, final CompletableFuture<String> answer) {
        writes.merge(file, answer, (earlier, newest) -> earlier.thenCombine(newest, (_, reason) -> reason));
    }

    /** Whether one of {@code files} is held; then a notice that starts with {@code notDone} says so. */
    boolean refuses(final Collection<Path> files, final String notDone) {
        final List<Path> busy = held.stream()
                .filter(h -> files.stream().anyMatch(f -> f.startsWith(h) || h.startsWith(f))).toList();
        if (busy.isEmpty()) {
            return false;
        }
        tell(Notice.Level.ERROR, notDone + ": the comparison window's earlier write of " + names(busy)
                + " is still under way; wait until it ends");
        return true;
    }

    /**
     * Runs {@code drop}, then {@code then} once no write of {@code files} is under way, those begun meanwhile among
     * them; what was typed meanwhile is dropped too. Neither runs when a file is held.
     */
    void afterWrites(final Set<Path> files, final String notDone, final Runnable drop, final Runnable then) {
        if (refuses(files, notDone)) {
            return;
        }
        drop.run();
        if (underWay(files).isEmpty()) {
            then.run();
            return;
        }
        held.addAll(files);
        await(new Ask(files, notDone, drop, then, System.nanoTime() + bound.toNanos()));
    }

    private static String names(final Collection<Path> files) {
        return files.stream().sorted().map(f -> f.getFileName().toString()).collect(Collectors.joining(", "));
    }

    /** The files among {@code files}, or inside one that is a folder, whose writes have not ended. */
    private Set<Path> underWay(final Set<Path> files) {
        return writes.entrySet().stream()
                .filter(w -> !w.getValue().isDone() && files.stream().anyMatch(w.getKey()::startsWith))
                .map(Map.Entry::getKey).collect(Collectors.toSet());
    }

    private void await(final Ask ask) {
        CompletableFuture.allOf(underWay(ask.files()).stream().map(writes::get).toArray(CompletableFuture<?>[]::new))
                .orTimeout(ask.deadlineNanos() - System.nanoTime(), TimeUnit.NANOSECONDS)
                .whenComplete((_, _) -> Edt.later(() -> waited(ask)));
    }

    /** All writes ended: {@code ask} is done; a newer one began: waits on; time is up: the user is told. */
    private void waited(final Ask ask) {
        final Set<Path> busy = underWay(ask.files());
        if (busy.isEmpty()) {
            held.removeAll(ask.files());
            ask.drop().run();
            ask.then().run();
            return;
        }
        if (ask.deadlineNanos() - System.nanoTime() > 0) {
            await(ask);
            return;
        }
        held.removeAll(ask.files());
        held.addAll(busy);
        LOG.log(System.Logger.Level.WARNING, "the comparison window's write has not answered [files=" + busy
                + ", seconds=" + bound.toSeconds() + ']');
        tell(Notice.Level.ERROR, ask.notDone() + ": the comparison window's edits of " + names(busy)
                + " are still being written; a notice says when that ends");
        busy.forEach(this::tellEnd);
    }

    /** Tells how the writes of {@code file}, given up on, end: once the newest has, those begun meanwhile included. */
    private void tellEnd(final Path file) {
        final CompletableFuture<String> newest = writes.get(file);
        newest.thenAccept(reason -> Edt.later(() -> {
            if (writes.get(file) == newest) {
                endedLate(file, reason);
            } else {
                tellEnd(file);
            }
        }));
    }

    /** From now on {@code file} can be rolled back or removed again. */
    private void endedLate(final Path file, final String reason) {
        held.remove(file);
        LOG.log(System.Logger.Level.INFO, "the comparison window's late write has ended [file=" + file + ", reason="
                + reason + ']');
        if (reason == null) {
            tell(Notice.Level.INFO, "The comparison window's edits of " + names(List.of(file))
                    + " are written now; it can be rolled back or removed again");
        } else {
            tell(Notice.Level.ERROR, "The comparison window's edits of " + names(List.of(file))
                    + " were not written: " + reason + "; it can be rolled back or removed again");
        }
    }

    private void tell(final Notice.Level level, final String text) {
        intents.dispatch(new Intent.Notify(level, text, false));
    }

    /** What waits: {@code drop} then {@code then}, given up at {@code deadlineNanos} of the monotonic clock. */
    private record Ask(Set<Path> files, String notDone, Runnable drop, Runnable then, long deadlineNanos) {
    }
}
