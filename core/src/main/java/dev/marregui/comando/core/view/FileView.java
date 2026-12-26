package dev.marregui.comando.core.view;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.model.HomeDir;

/**
 * A file shown as a view, read the one way every caller shows a file (the user's click on a link, Claude's
 * {@code ui_open_file}): titled with its parent folder, so two files with one name get two tabs; a Markdown file at no
 * particular line rendered, an MP4 video played at any size in the lower panel, any other text file as text coloured
 * by its extension at the line; a file that is not UTF-8 text said to be binary rather than shown. A Markdown or text
 * view names its file, which the window follows: the view is read again when the file changes on disk.
 *
 * @param path   the file, absolute
 * @param title  the view's title: {@code folder/name}
 * @param binary true when the file is not UTF-8 text: the view says so instead of showing it
 */
public record FileView(Path path, String title, ViewSpec spec, boolean binary) {

    /** Files larger than this are not shown. */
    public static final long MAX_BYTES = 4L * 1024 * 1024;

    /** Whether {@code file} is an HTML page: its name ends in {@code .html} or {@code .htm}, in any case. */
    public static boolean isPage(final Path file) {
        final Path name = file.getFileName();
        final String n = name == null ? "" : name.toString().toLowerCase(Locale.ROOT);
        return n.endsWith(".html") || n.endsWith(".htm");
    }

    /**
     * Whether {@code file} is a video the view plays: its name ends in {@code .mp4} or {@code .m4v}, in any case. The
     * container says nothing of the codecs inside; the player says when it cannot decode them.
     */
    public static boolean isVideo(final Path file) {
        final Path name = file.getFileName();
        final String n = name == null ? "" : name.toString().toLowerCase(Locale.ROOT);
        return n.endsWith(".mp4") || n.endsWith(".m4v");
    }

    /**
     * {@code path} as typed ({@code ~/x} under the home folder; relative to {@code baseDir}) as an absolute path.
     */
    public static Path resolve(final String path, final String baseDir) {
        final Path p = Path.of(HomeDir.expand(path));
        return p.isAbsolute() ? p : Path.of(baseDir).resolve(p);
    }

    /**
     * Reads {@code path} as a view at {@code line} (0 for none).
     *
     * @throws IOException whose message says why, without the path, for the caller to put after it: no such file, not
     *                     a file, larger than the limit, or the reason the read failed
     */
    public static FileView read(final Path path, final int line) throws IOException {
        if (!Files.exists(path)) {
            throw new IOException("no such file");
        }
        if (!Files.isRegularFile(path)) {
            throw new IOException("not a file");
        }
        final Path parent = path.getParent() == null ? null : path.getParent().getFileName();
        final String title = (parent == null ? "" : parent + "/") + path.getFileName();
        // a video is played from the file, not read into the view: no size limit, and a line means nothing in it
        if (isVideo(path)) {
            return new FileView(path, title, new ViewSpec.Video(path.toString()), false);
        }
        byte[] bytes;
        // the read itself is bounded: a file that grows between a size check and the read is still refused
        try {
            bytes = Mapped.head(path, MAX_BYTES + 1L);
        } catch (final FileSystemException e) {
            throw new IOException(e.getReason() != null ? e.getReason() : e.getClass().getSimpleName(), e);
        }
        if (bytes.length > MAX_BYTES) {
            throw new IOException("larger than " + MAX_BYTES / (1024 * 1024) + " MB");
        }
        final String ext = extension(path);
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (final CharacterCodingException _) {
            return new FileView(path, title, new ViewSpec.Text(path.toString(),
                    path.getFileName() + " is a binary file of " + bytes.length + " bytes; only text files are shown.",
                    "", 0), true);
        }
        final ViewSpec spec = (ext.equals("md") || ext.equals("markdown")) && line <= 0
                ? new ViewSpec.Markdown(text, path.toString())
                : new ViewSpec.Text(path.toString(), text, ext, line, true);
        return new FileView(path, title, spec, false);
    }

    /** The extension in lower case, empty when none: the syntax a text view colours by. */
    public static String extension(final Path path) {
        final String n = path.getFileName().toString().toLowerCase(Locale.ROOT);
        final int dot = n.lastIndexOf('.');
        return dot <= 0 ? "" : n.substring(dot + 1);
    }

    /**
     * Where the view goes: a video to the lower panel, whose tabs stay whichever panel has the keyboard, each video in
     * a tab of its own; any other file to the side pane.
     */
    public Placement placement() {
        return spec instanceof ViewSpec.Video ? Placement.LOWER : Placement.SIDE;
    }
}
