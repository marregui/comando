package dev.marregui.comando.ui.shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.TreeMap;
import java.util.prefs.BackingStoreException;
import java.util.prefs.Preferences;
import java.util.regex.Pattern;

import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonException;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.model.AtomicFiles;

/**
 * comando's own settings, kept with its other state in the data root as {@code settings.json} (record 106): one JSON
 * object of keys, each a string, a number or a boolean, in key order, after its schema's {@code version} (record 133;
 * a file without it is version 1). Read once when the window opens; written whole, atomically, by {@link #flush}
 * after a change. A file of a later version, or one the disk did not give, is kept as it is and never written: the
 * window runs on the defaults and {@link #refusal} says why. Without a file, the values kept before in the user's Java
 * preferences are read once and written to it; the preferences stay as they were. A window without a data root (some
 * tests) keeps its settings in memory. EDT only.
 */
final class Settings {

    /** The schema's version this comando reads and writes, and the key that names it. */
    static final int VERSION = 1;
    static final String VERSION_KEY = "version";
    private static final System.Logger LOG = System.getLogger(Settings.class.getName());
    private static final Pattern INT = Pattern.compile("-?\\d{1,9}");
    private static final DateTimeFormatter ASIDE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    private final Path file;
    private final TreeMap<String, Object> values;
    private boolean dirty;
    /** A file of a later version, or one that could not be read: kept as it is, never written. */
    private boolean refused;
    /** Why the file is not read, in the words the user is told once (record 133); empty when it read. */
    private String refusal = "";

    private Settings(final Path file, final TreeMap<String, Object> values) {
        this.file = file;
        this.values = values;
    }

    /** Why the file was not read, for the user, once (record 133); empty when it read. */
    String refusal() {
        return refusal;
    }

    /** Settings that live as long as the window: nothing is read or written. */
    static Settings inMemory() {
        return new Settings(null, new TreeMap<>());
    }

    /**
     * The settings in {@code file}; when it does not exist yet, those kept in {@code legacy}, which is left as it was,
     * written to it. A file that is no JSON is kept aside as {@code settings.json.unreadable-} and the time; one the
     * disk did not give stays in its place, unwritten. Either way the settings start empty and {@link #refusal} says
     * why.
     */
    static Settings open(final Path file, final Preferences legacy) {
        if (Files.exists(file)) {
            try {
                final JsonNode root = Mapped.read(file, m -> Json.readTree(m.stream()));
                final int version = root != null && root.isObject() ? root.path(VERSION_KEY).asInt(1) : 1;
                if (version > VERSION) {
                    final Settings later = new Settings(file, new TreeMap<>());
                    later.refused = true;
                    later.refusal = file.getFileName() + " is of version " + version
                            + ", written by a later comando; this one reads version "
                            + VERSION + ". It is kept as it is and nothing is saved to it until a comando that reads "
                            + "it runs; the window runs on its defaults";
                    LOG.log(System.Logger.Level.WARNING, later.refusal + " [file=" + file + ']');
                    return later;
                }
                return new Settings(file, read(root));
            } catch (final IOException e) {
                // the bytes may be whole and only the read failed, so nothing is moved and nothing written over them
                LOG.log(System.Logger.Level.WARNING, "cannot read the settings, not written until they read [file="
                        + file + ']', e);
                return kept(file);
            } catch (final JsonException e) {
                return aside(file, e);
            }
        }
        final Settings s = new Settings(file, fromPreferences(legacy));
        s.dirty = !s.values.isEmpty();
        s.flush();
        return s;
    }

    /** The preferences' values, each typed as it reads: an integer, true or false, else text. */
    static TreeMap<String, Object> fromPreferences(final Preferences prefs) {
        final TreeMap<String, Object> out = new TreeMap<>();
        try {
            for (final String key : prefs.keys()) {
                final String v = prefs.get(key, null);
                if (v != null) {
                    out.put(key, INT.matcher(v).matches() ? Integer.valueOf(v)
                            : v.equals("true") || v.equals("false") ? Boolean.valueOf(v) : v);
                }
            }
        } catch (final BackingStoreException | IllegalStateException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot read the earlier preferences", e);
        }
        return out;
    }

    String get(final String key, final String otherwise) {
        final Object v = values.get(key);
        return v == null ? otherwise : v.toString();
    }

    int getInt(final String key, final int otherwise) {
        return values.get(key) instanceof Integer i ? i : otherwise;
    }

    boolean getBoolean(final String key, final boolean otherwise) {
        return values.get(key) instanceof Boolean b ? b : otherwise;
    }

    void put(final String key, final String value) {
        set(key, value);
    }

    void putInt(final String key, final int value) {
        set(key, value);
    }

    void putBoolean(final String key, final boolean value) {
        set(key, value);
    }

    void remove(final String key) {
        dirty |= values.remove(key) != null;
    }

    /** The keys and values as kept, a copy: for a family of keys under one prefix, and for tests. */
    Map<String, Object> values() {
        return Map.copyOf(values);
    }

    /** Writes the settings when they changed since the last write: to a file beside it, then moved over it. */
    void flush() {
        if (!dirty || file == null || refused) {
            dirty = false;
            return;
        }
        final ObjectNode root = Json.object();
        root.put(VERSION_KEY, VERSION);
        values.forEach((k, v) -> {
            switch (v) {
                case Integer i -> root.put(k, i);
                case Boolean b -> root.put(k, b);
                default -> root.put(k, v.toString());
            }
        });
        try {
            Files.createDirectories(file.getParent());
            AtomicFiles.write(file, Json.prettyBytes(root));
            dirty = false;
        } catch (final IOException | JsonException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot write the settings [file=" + file + ']', e);
        }
    }

    /** Empty settings over a file that could not be read: it stays where it is and is not written. */
    private static Settings kept(final Path file) {
        final Settings s = new Settings(file, new TreeMap<>());
        s.refused = true;
        s.refusal = file.getFileName() + " could not be read. It is kept as it is and nothing is saved to it until a"
                + " start that reads it; the window runs on its defaults";
        return s;
    }

    /** Empty settings after a file that is no JSON, moved to a name of its own so no earlier copy is lost. */
    private static Settings aside(final Path file, final JsonException e) {
        final Path copy = file.resolveSibling(file.getFileName() + ".unreadable-"
                + ASIDE_TIME.format(LocalDateTime.now()));
        LOG.log(System.Logger.Level.WARNING, "cannot parse the settings, kept aside [file=" + file + ", copy=" + copy
                + ']', e);
        try {
            Files.move(file, copy);
        } catch (final IOException moved) {
            LOG.log(System.Logger.Level.WARNING, "cannot keep the settings aside [file=" + file + ']', moved);
            return kept(file);
        }
        final Settings s = new Settings(file, new TreeMap<>());
        s.refusal = file.getFileName() + " is not valid JSON. It is kept as " + copy.getFileName()
                + "; the window starts on its defaults";
        return s;
    }

    private static TreeMap<String, Object> read(final JsonNode root) {
        final TreeMap<String, Object> out = new TreeMap<>();
        if (root != null && root.isObject()) {
            root.properties().forEach(e -> {
                if (e.getKey().equals(VERSION_KEY)) {
                    return;
                }
                final JsonNode v = e.getValue();
                if (v.isBoolean()) {
                    out.put(e.getKey(), v.booleanValue());
                } else if (v.isIntegralNumber() && v.canConvertToInt()) {
                    out.put(e.getKey(), v.intValue());
                } else if (v.isValueNode()) {
                    out.put(e.getKey(), v.asString(""));
                }
            });
        }
        return out;
    }

    private void set(final String key, final Object value) {
        if (key.equals(VERSION_KEY)) {
            throw new IllegalArgumentException("the key names the file's schema, not a setting [key=" + VERSION_KEY
                    + ']');
        }
        dirty |= !value.equals(values.put(key, value));
    }
}
