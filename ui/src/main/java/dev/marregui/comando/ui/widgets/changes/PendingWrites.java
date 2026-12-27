package dev.marregui.comando.ui.widgets.changes;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import dev.marregui.comando.core.model.RepoStatus;

/**
 * The edits on their way to disk, by file: those whose write has not answered yet, and those whose write failed, which
 * wait to be written again. Every write has a number, and only the answer of a file's newest write counts: an older
 * one that comes late says nothing of the text that followed it. Used by one thread, the caller's event thread.
 */
final class PendingWrites {

    /** The writes whose answer is awaited, the newest of each file, in the order the files' first began. */
    private final Map<Path, UnderWay> underWay = new LinkedHashMap<>();
    /** The edits whose newest write failed, in the order they failed; never of a file with a write under way. */
    private final Map<Path, Edits> unsaved = new LinkedHashMap<>();
    /** The number of the last write begun. */
    private long begun;

    /**
     * Counts a write of {@code edits}, just started, as its file's newest; returns the number to take its answer with.
     * {@code answer} completes, never with an exception, with null once written, else with why not.
     */
    long begin(final Edits edits, final CompletableFuture<String> answer) {
        begun++;
        underWay.put(edits.file(), new UnderWay(begun, edits, answer));
        unsaved.remove(edits.file());
        return begun;
    }

    /**
     * Takes the answer of write {@code number}: the edits are done with once {@code written}, else they wait to be
     * written again. False, and nothing changes, when a newer write of the file followed or the file was forgotten.
     */
    boolean answered(final long number, final Edits edits, final boolean written) {
        final UnderWay newest = underWay.get(edits.file());
        if (newest == null || newest.number() != number) {
            return false;
        }
        underWay.remove(edits.file());
        if (!written) {
            unsaved.put(edits.file(), edits);
        }
        return true;
    }

    /** The answers awaited, one for each file with a write under way. */
    List<CompletableFuture<String>> answers() {
        return underWay.values().stream().map(UnderWay::answer).toList();
    }

    boolean underWay(final Path file) {
        return underWay.containsKey(file);
    }

    /** The newest edits of {@code file} not known to be on disk; null when there are none. */
    Edits latest(final Path file) {
        final UnderWay writing = underWay.get(file);
        return writing == null ? unsaved.get(file) : writing.edits();
    }

    /** The files with edits not known to be on disk: {@code at} itself, or those inside it when it is a folder. */
    List<Path> inside(final Path at) {
        return Stream.concat(underWay.keySet().stream(), unsaved.keySet().stream()).filter(f -> f.startsWith(at))
                .toList();
    }

    /** Hands over the edits of {@code file} whose write failed, for the caller to keep; null when there are none. */
    Edits take(final Path file) {
        return unsaved.remove(file);
    }

    /** The edits to write again, the oldest failure first. */
    List<Edits> waiting() {
        return List.copyOf(unsaved.values());
    }

    /**
     * Drops the edits of {@code file}; the answer of a write under way will no longer count. Returns that answer, since
     * the write may reach the disk yet; a completed one when no write is under way.
     */
    CompletableFuture<String> forget(final Path file) {
        unsaved.remove(file);
        final UnderWay writing = underWay.remove(file);
        return writing == null ? CompletableFuture.completedFuture(null) : writing.answer();
    }

    /** The text to write into a changed file of the repository at {@code root}. */
    record Edits(String root, RepoStatus.FileChange change, String text) {

        Path file() {
            return Path.of(root).resolve(change.path());
        }
    }

    private record UnderWay(long number, Edits edits, CompletableFuture<String> answer) {
    }
}
