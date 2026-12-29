package dev.marregui.comando.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.model.AtomicFiles;
import dev.marregui.comando.ui.PanelTexts;

/**
 * Each panel's text as a file of its own. A panel's own file is Markdown in one folder, named after the panel's title;
 * it is written when the panel is created, follows the panel's renames, stays while the panel is closed, and goes only
 * when the panel is removed or the file is deleted outside comando. A panel opened on a file elsewhere (a document from
 * the folder tabs (Kit, Brain)) is bound to that path: comando never renames or deletes it. No file is
 * overwritten after an edit made outside comando: {@link #outside} reports the outside text so the panel can take it,
 * and a write that finds an outside edit nobody took keeps it next to the file under another name. Writes go to a
 * temporary file moved over the old one, as the store files do.
 * <p>
 * The store's writer thread calls every method that writes, and {@link #bind}; {@link #file} is called from the EDT,
 * and only reads a binding, which a new name never takes.
 */
final class PanelFiles {

    static final String EXTENSION = ".md";
    static final int NAME_CHARS = 80;
    private static final System.Logger LOG = System.getLogger(PanelFiles.class.getName());
    private static final DateTimeFormatter ASIDE = DateTimeFormatter.ofPattern("yyyy-MM-dd HHmmss", Locale.ROOT);

    private final Path dir;
    private final Consumer<String> notices;
    /**
     * Panel id to its file: a name in the folder, or an absolute path for a file elsewhere; kept after the panel
     * closed, so a reopened panel finds its file.
     */
    private final Map<String, String> names = new ConcurrentHashMap<>();
    /** Panel id to the title its file is named after. */
    private final Map<String, String> titles = new ConcurrentHashMap<>();
    private final Map<String, FileStamp> stamps = new ConcurrentHashMap<>();
    /** Outside versions already reported and not yet taken or overwritten, so each is reported once. */
    private final Map<String, FileStamp> reported = new ConcurrentHashMap<>();
    /** Panels whose file was deleted outside comando and reported: never written again until the panel is removed. */
    private final Set<String> gone = ConcurrentHashMap.newKeySet();

    PanelFiles(final Path dir, final Consumer<String> notices) {
        this.dir = dir;
        this.notices = notices;
    }

    Path dir() {
        return dir;
    }

    Optional<Path> file(final String id) {
        return Optional.ofNullable(names.get(id)).map(this::path);
    }

    /** The stored name of a panel's file: its name in the folder, or its absolute path elsewhere. */
    Optional<String> storedName(final String id) {
        return Optional.ofNullable(names.get(id));
    }

    /** True when the panel is bound to a file elsewhere rather than to a file of the folder. */
    boolean document(final String id) {
        final String name = names.get(id);
        return name != null && !owned(name);
    }

    /** Binds a stored panel to its file and returns the file's text; empty when the file is missing. */
    String read(final String id, final String title, final String name) throws IOException {
        final Path f = path(name);
        final boolean exists = Files.isRegularFile(f);
        // the stamp from before the read: an editor writing the file while it is read leaves another stamp, so the
        // next check reads the whole file again rather than the panel keeping a part of it
        final FileStamp before = exists ? FileStamp.of(f) : null;
        if (!owned(name)) {
            // a document stays bound to its path even when it cannot be read: its text is never moved into the folder
            names.put(id, name);
            titles.put(id, title);
        }
        // a panel's own file that cannot be read leaves the panel unbound, so the next save takes another name instead
        final String text = exists ? Mapped.text(f) : "";
        names.put(id, name);
        titles.put(id, title);
        if (exists) {
            stamps.put(id, before);
        } else {
            stamps.remove(id);
        }
        return text;
    }

    /**
     * Binds a new panel to an existing file and returns its text, or empty with the reason when it is gone or
     * unreadable. A file of the folder is bound by its name; a file elsewhere by its absolute path.
     */
    Result bind(final String id, final Path file) {
        final Path f = file.toAbsolutePath().normalize();
        if (!Files.isRegularFile(f)) {
            return Result.refused(f.getFileName() + " no longer exists");
        }
        final String name = f.getParent().equals(dir.toAbsolutePath().normalize()) ? f.getFileName().toString()
                : f.toString();
        try {
            final String text = read(id, title(f), name);
            return new Result(text, "");
        } catch (final IOException e) {
            return Result.refused("Cannot read " + f.getFileName() + ": " + e.getMessage());
        }
    }

    /** The title a file gives a panel opened on it: its name without the extension. */
    static String title(final Path file) {
        return PanelTexts.titleOf(file);
    }

    /**
     * The file name of an open panel with this title: a new panel gets a free name, a renamed one moves its file
     * to a free name for the new title. {@code open} lists the open panels' ids, whose names are taken.
     */
    String name(final String id, final String title, final Collection<String> open) throws IOException {
        final String current = names.get(id);
        if (current != null && (title.equals(titles.get(id)) || !owned(current))) {
            // a file elsewhere keeps its name whatever the panel is called
            titles.put(id, title);
            return current;
        }
        final String next = free(safe(title), id, open);
        if (current != null && !current.equals(next)) {
            final Path from = path(current);
            if (Files.exists(from)) {
                Files.createDirectories(dir);
                Files.move(from, dir.resolve(next));
            }
        }
        names.put(id, next);
        titles.put(id, title);
        return next;
    }

    /**
     * The text of a panel's file when someone else wrote it since comando's last write, read or {@link #accept},
     * once per outside version; empty when unchanged, missing, already reported, or written to while being read.
     */
    Optional<Outside> outside(final String id) throws IOException {
        final String name = names.get(id);
        if (name == null) {
            return Optional.empty();
        }
        final Path f = path(name);
        if (!Files.isRegularFile(f)) {
            return Optional.empty();
        }
        final FileStamp now = FileStamp.of(f);
        if (now.equals(stamps.get(id)) || now.equals(reported.get(id))) {
            return Optional.empty();
        }
        final String text = Mapped.text(f);
        // an editor still writing changes the stamp under the read: the next look gets the whole text
        if (!FileStamp.of(f).equals(now)) {
            return Optional.empty();
        }
        reported.put(id, now);
        return Optional.of(new Outside(text, now));
    }

    /** A panel took the outside text: its file is as comando knows it again. */
    void accept(final String id, final FileStamp stamp) {
        stamps.put(id, stamp);
        reported.remove(id);
    }

    /**
     * True once when a panel's file that comando wrote or read is gone: its panel is removed, so the file is not
     * written again by {@link #unwritten}; a save of edits made before the deletion was seen still writes it.
     */
    boolean deleted(final String id) {
        final String name = names.get(id);
        if (name == null || !stamps.containsKey(id) || Files.exists(path(name))) {
            return false;
        }
        stamps.remove(id);
        reported.remove(id);
        gone.add(id);
        return true;
    }

    /** A panel's own file named and never written or read: a new panel's, written at once, empty or not. */
    boolean unwritten(final String id) {
        final String name = names.get(id);
        return name != null && owned(name) && !stamps.containsKey(id) && !gone.contains(id)
                && !Files.exists(path(name));
    }

    /** The panel was removed: its own file is deleted, a file elsewhere stays; comando forgets both. */
    void remove(final String id) throws IOException {
        final String name = names.remove(id);
        titles.remove(id);
        stamps.remove(id);
        reported.remove(id);
        gone.remove(id);
        if (name != null && owned(name)) {
            Files.deleteIfExists(path(name));
        }
    }

    /**
     * Writes a panel's text; an edit made outside comando that no panel took is kept aside first. The text goes to a
     * temporary file before the check, so only the instant between the check and the replacing move is left for an
     * outside write to land in unseen: without a lock every editor shares, no check can close it.
     *
     * @throws IOException when the file cannot be written, or {@code text} has no UTF-8 form ({@link #utf8})
     */
    void write(final String id, final String text) throws IOException {
        final String name = names.get(id);
        if (name == null) {
            throw new IllegalStateException("the panel has no file [panel=" + id + ']');
        }
        final Path f = path(name);
        if (!Files.isDirectory(f.getParent())) {
            Files.createDirectories(f.getParent()); // on a folder that exists it throws and catches inside the JDK
        }
        AtomicFiles.write(f, utf8(text), (from, to, options) -> {
            keepAside(id, to);
            Files.move(from, to, options);
        });
        stamps.put(id, FileStamp.of(f));
        reported.remove(id);
        gone.remove(id);
    }

    /**
     * Replaces {@code f}'s text, or writes it with its folders, through a temporary file: whole or not at all.
     *
     * @throws IOException when the file cannot be written, or {@code text} has no UTF-8 form ({@link #utf8})
     */
    static void replace(final Path f, final String text) throws IOException {
        if (!Files.isDirectory(f.getParent())) {
            Files.createDirectories(f.getParent());
        }
        AtomicFiles.write(f, utf8(text));
    }

    /** A title as a file name: no path separators, colons, control characters or leading dot; at most 80 characters. */
    static String safe(final String title) {
        final StringBuilder sb = new StringBuilder(title.length());
        for (int i = 0; i < title.length(); i++) {
            final char c = title.charAt(i);
            sb.append(c == '/' || c == '\\' || c == ':' || Character.isISOControl(c) ? '-' : c);
        }
        String s = sb.toString().strip().replaceAll("\\s+", " ");
        while (s.startsWith(".")) {
            s = s.substring(1).strip();
        }
        if (s.length() > NAME_CHARS) {
            // a character of two chars that the cap would split goes whole: half of one is no name on the disk
            final boolean split = Character.isSurrogatePair(s.charAt(NAME_CHARS - 1), s.charAt(NAME_CHARS));
            s = s.substring(0, split ? NAME_CHARS - 1 : NAME_CHARS).strip();
        }
        return s.isEmpty() ? "panel" : s;
    }

    /**
     * A file of the folder, which comando names, renames and deletes when its panel is removed; not a file elsewhere.
     * Only a plain file name is one: a stored name with a folder in it, {@code ../} included, is a file elsewhere.
     */
    private static boolean owned(final String name) {
        final Path p = Path.of(name);
        return !p.isAbsolute() && p.getNameCount() == 1 && !name.equals(".") && !name.equals("..");
    }

    /**
     * {@code text} as the bytes of a file. A text holding half of a surrogate pair has none: it is refused, saying
     * which character and where, rather than written with a question mark in its place.
     */
    private static byte[] utf8(final String text) throws IOException {
        int line = 1;
        int lineStart = 0;
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c == '\n') {
                line++;
                lineStart = i + 1;
            } else if (Character.isHighSurrogate(c) && i + 1 < text.length()
                    && Character.isLowSurrogate(text.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(c)) {
                throw new IOException("the text holds half of a character pair (U+%04X) at line %d, column %d,"
                        .formatted((int) c, line, i - lineStart + 1) + " which no UTF-8 file can hold");
            }
        }
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String stem(final String name) {
        final int dot = name.lastIndexOf('.');
        return dot <= 0 ? name : name.substring(0, dot);
    }

    private static String extension(final String name) {
        final int dot = name.lastIndexOf('.');
        return dot <= 0 ? "" : name.substring(dot);
    }

    private Path path(final String name) {
        final Path p = Path.of(name);
        if (p.isAbsolute() || owned(name)) {
            return dir.resolve(p);
        }
        return dir.resolve(p).toAbsolutePath().normalize();
    }

    /**
     * Moves aside a version of panel {@code id}'s file that comando neither wrote nor read; {@code file} is where the
     * panel's text goes next, the file itself when the panel is bound to a link.
     */
    private void keepAside(final String id, final Path file) throws IOException {
        if (!Files.exists(file) || FileStamp.of(file).equals(stamps.get(id))) {
            return;
        }
        final String name = file.getFileName().toString();
        final Path aside = file.resolveSibling(
                stem(name) + " (outside comando " + LocalDateTime.now(ZoneOffset.UTC).format(ASIDE) + ")"
                        + extension(name));
        Files.move(file, aside);
        LOG.log(System.Logger.Level.WARNING,
                "panel file changed outside comando, kept aside [file=" + file + ", aside=" + aside + "]");
        notices.accept(name + " changed outside comando; that version is kept as " + aside.getFileName());
    }

    /**
     * {@code base}, else {@code base 2}, {@code base 3}…: not a file in the folder, nor the name of another open panel.
     */
    private String free(final String base, final String id, final Collection<String> open) throws IOException {
        final Set<String> taken = new HashSet<>();
        for (final String other : open) {
            final String n = other.equals(id) ? null : names.get(other);
            if (n != null && owned(n)) {
                taken.add(n.toLowerCase(Locale.ROOT));
            }
        }
        final String own = names.get(id);
        if (Files.isDirectory(dir)) {
            try (final var files = Files.list(dir)) {
                files.map(p -> p.getFileName().toString())
                        .filter(n -> !n.equals(own))
                        .forEach(n -> taken.add(n.toLowerCase(Locale.ROOT)));
            }
        }
        // the folder may be on a case-insensitive file system, as APFS is by default
        String candidate = base + EXTENSION;
        for (int i = 2; taken.contains(candidate.toLowerCase(Locale.ROOT)); i++) {
            candidate = base + " " + i + EXTENSION;
        }
        return candidate;
    }

    /** A file's text written outside comando, with the stamp to {@link #accept} once a panel took it. */
    record Outside(String text, FileStamp stamp) {
    }

    /** Text read for a panel, or the reason it could not be. */
    record Result(String text, String error) {
        static Result refused(final String error) {
            return new Result("", error);
        }
    }
}
