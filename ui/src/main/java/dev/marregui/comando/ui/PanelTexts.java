package dev.marregui.comando.ui;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import dev.marregui.comando.core.model.PanelId;

/** Where editor text lives between runs of comando: one file per panel, in one folder. */
public interface PanelTexts {

    /**
     * Whether two paths name one file, as the store decides it: absolute, normalised, ignoring case (macOS's default
     * volume). The one rule for "this file is already open", in the store and in the window.
     */
    static boolean samePath(final Path a, final Path b) {
        return a.toAbsolutePath().normalize().toString().equalsIgnoreCase(b.toAbsolutePath().normalize().toString());
    }

    /** Whether a panel on {@code file} shows a log: read-only, following its end as it grows. */
    static boolean isLog(final Path file) {
        return file.getFileName() != null && file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".log");
    }

    /**
     * The title a file of the panels' folder gives the panel opened on it: its name without a {@code .md} extension, as
     * the panel's own file is named after its title.
     */
    static String titleOf(final Path file) {
        final String name = file.getFileName().toString();
        return (name.toLowerCase(Locale.ROOT).endsWith(".md") ? name.substring(0, name.length() - 3) : name).strip();
    }

    /**
     * The title a file elsewhere gives the panel opened on it: its name with its extension, so it never reads as a
     * panel of comando's own or a session's; when {@code taken} says that is some panel's title already, the name and
     * its folder, {@code README.md · docs}.
     */
    static String documentTitle(final Path file, final Predicate<String> taken) {
        final String name = file.getFileName().toString().strip();
        final Path parent = file.toAbsolutePath().normalize().getParent();
        if (!taken.test(name) || parent == null) {
            return name;
        }
        return name + " · " + (parent.getFileName() == null ? parent.toString() : parent.getFileName().toString());
    }

    String load(PanelId panel);

    /** The text changed; the store saves it after a quiet period. */
    void changed(PanelId panel, String text);

    /** The panel closed: a panel of comando's own keeps its text and file; a document's file gets its last text. */
    void forget(PanelId panel);

    /** The panel was removed: its own file is deleted, a document's stays. */
    default void delete(final PanelId panel) {
        forget(panel);
    }

    /**
     * Writes the panels now rather than after the quiet period; completes with null once written, or with the
     * reason the write failed.
     */
    default CompletableFuture<String> saveNow() {
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Replaces {@code file}'s text, written whole or not at all, off the caller's thread; completes with null once
     * written, or with the reason it was not. A panel open on the file takes the new text as any change made outside
     * it. Writes of one file reach it in the order they were handed over.
     */
    default CompletableFuture<String> write(final Path file, final String text) {
        return CompletableFuture.completedFuture("files are not written here");
    }

    /** The panel's file, once it has one; it stays known after the panel closed. */
    default Optional<Path> file(final PanelId panel) {
        return Optional.empty();
    }

    /**
     * True when the panel was opened on a file outside the panels' folder, a document from the folder tabs (Kit,
     * Brain) or any file opened: it shows as that file's language, not as the panel's own SQL and
     * prompts.
     */
    default boolean document(final PanelId panel) {
        return false;
    }

    /** The folder of the panels' files; empty when text is not kept in files. */
    default Optional<Path> folder() {
        return Optional.empty();
    }

    /**
     * Binds a new panel to an existing file of the folder and loads its text, off the EDT; completes with what came of
     * it.
     */
    default CompletableFuture<Opened> open(final PanelId panel, final Path file) {
        return CompletableFuture.completedFuture(Opened.refused("panel text is not kept in files"));
    }

    /**
     * Looks at the panels' files for outside changes now, off the caller's thread; completes once each change was
     * reported to {@link #onOutsideChange}, or taken by a closed panel.
     */
    default CompletableFuture<Void> checkNow() {
        return CompletableFuture.completedFuture(null);
    }

    /** Where outside changes to open panels' files are reported, from the store's thread. */
    default void onOutsideChange(final Consumer<Outside> listener) {
    }

    /**
     * Where deleted panel files are reported, from the store's thread: a document's file or a panel's own, deleted
     * outside comando while the panel had no unsaved edits; the window then removes the panel.
     */
    default void onDeleted(final Consumer<Deleted> listener) {
    }

    /**
     * What came of {@link #open}: the panel bound to the file, the file already open in another panel, or a refusal.
     */
    record Opened(Kind kind, String reason) {

        public static final Opened BOUND = new Opened(Kind.BOUND, "");

        public static Opened alreadyOpen(final String name) {
            return new Opened(Kind.ALREADY_OPEN, name + " is already open");
        }

        /** {@code reason} empty: bound. */
        public static Opened refused(final String reason) {
            return reason.isEmpty() ? BOUND : new Opened(Kind.REFUSED, reason);
        }

        public enum Kind { BOUND, ALREADY_OPEN, REFUSED }
    }

    /**
     * A panel's file got new text from outside comando. {@code take}, called on the EDT, makes it the panel's
     * text and answers true; it answers false while the panel has edits not yet saved, whose save then keeps the
     * outside version next to the file.
     */
    record Outside(PanelId panel, String file, String text, BooleanSupplier take) {
    }

    /**
     * A panel's file, {@code file} by name, was deleted outside comando while the panel had no unsaved edits.
     * {@code remove}, called on the EDT, answers false when edits were typed since: the panel stays, and their save
     * writes the file again.
     */
    record Deleted(PanelId panel, String file, BooleanSupplier remove) {
    }
}
