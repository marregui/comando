package dev.marregui.comando.ui.kit.text;

import java.awt.Component;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;

import com.github.weisj.jsvg.SVGDocument;
import com.github.weisj.jsvg.parser.LoaderContext;
import com.github.weisj.jsvg.parser.SVGLoader;
import com.github.weisj.jsvg.parser.resources.ResourcePolicy;
import com.github.weisj.jsvg.view.FloatSize;
import com.github.weisj.jsvg.view.ViewBox;

import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.loop.ExecutorStop;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.model.AtomicFiles;
import dev.marregui.comando.ui.kit.async.Waiters;

/**
 * The pictures a Markdown document names by a local path, for the preview: a PNG, JPEG or GIF as it is, an SVG drawn
 * once into a PNG in a cache folder. Nothing comes from the network: a web address is not resolved to a picture, and
 * an SVG may name only files beside it. Pictures are read on the {@code local-images} strand, one at a time; whoever
 * asked hears when it is ready, and a picture changed on disk is read again.
 */
public final class LocalImages {

    /** Pixels per point of a drawn SVG: drawn twice as large and shown at half, sharp on a Retina screen. */
    static final int SCALE = 2;
    /** The largest file read as a picture. */
    static final long MAX_BYTES = 32L * 1024 * 1024;
    /** The largest side, in points, an SVG is drawn at. */
    static final int MAX_SIDE = 4096;
    private static final System.Logger LOG = System.getLogger(LocalImages.class.getName());
    /** The size an SVG that states none is drawn at. */
    private static final int DEFAULT_SIDE = 300;
    private static final Set<String> RASTER = Set.of("png", "jpg", "jpeg", "gif");
    private static final String SVG = "svg";

    /** Written by the thread that starts comando, and by tests; read by any thread that shows a picture or closes. */
    private static volatile LocalImages installed = new LocalImages(null);

    private final Path cache;
    private final Map<Key, Picture> read = new ConcurrentHashMap<>();
    /** Keys being read, with who waits for each. */
    private final Waiters<Key> waiting = new Waiters<>();
    private final ExecutorService reader =
            Threads.strand("local-images");

    /** Pictures read from disk, SVGs drawn into {@code cache}; without a cache an SVG is not shown. */
    LocalImages(final Path cache) {
        this.cache = cache;
    }

    /** The pictures the previews use. */
    public static LocalImages current() {
        return installed;
    }

    /** Draws SVGs into {@code cache} from now on. */
    public static void install(final Path cache) {
        installed.close();
        installed = new LocalImages(cache);
    }

    /** Stops reading: a picture being read is abandoned. */
    public static void shutdown() {
        installed.close();
    }

    /**
     * The picture file an image link names, as {@link LocalLinks#file} reads it: a PNG, JPEG, GIF or SVG; empty for
     * any other kind of file.
     */
    public static Optional<Path> resolve(final Path folder, final String destination) {
        return LocalLinks.file(folder, destination).filter(f -> shown(f.getFileName().toString()));
    }

    /**
     * The picture {@code file} holds, or why there is none; when it is not read yet, reading starts and
     * {@code whenReady} runs, on the reading thread, once it is read or refused: once, however often the same callback
     * is handed in meanwhile.
     */
    public Picture picture(final Path file, final Runnable whenReady) {
        Key key;
        try {
            if (!Files.isRegularFile(file)) {
                return new Picture.Unavailable("no such file: " + file.getFileName());
            }
            key = new Key(file, Files.getLastModifiedTime(file).toMillis(), Files.size(file));
        } catch (final IOException e) {
            return new Picture.Unavailable("cannot read " + file.getFileName() + ": " + e.getMessage());
        }
        final Picture known = read.get(key);
        if (known != null) {
            return known;
        }
        if (waiting.join(key, whenReady)) {
            try {
                reader.execute(() -> read(key));
            } catch (final RejectedExecutionException _) {
                waiting.abandon(key);
                return new Picture.Unavailable("comando is closing");
            }
        }
        return new Picture.Pending();
    }

    void close() {
        ExecutorStop.now("local-images", reader);
    }

    /**
     * What an SVG may load: embedded data, and files in its folder or below it. The library's relative policy alone
     * resolves {@code //host/x.png} to {@code file://host/x.png}, which the JDK opens on that machine, and
     * {@code ../x.png} to a file outside the folder.
     */
    static ResourcePolicy beside(final Path svg) {
        final Path folder = svg.toAbsolutePath().normalize().getParent();
        return new ResourcePolicy() {
            @Override
            public URI resolveResourceURI(final URI base, final String path) {
                return confine(ResourcePolicy.ALLOW_RELATIVE.resolveResourceURI(base, path));
            }

            @Override
            public URI resolveResourceURI(final URI base, final URI resource) {
                return confine(ResourcePolicy.ALLOW_RELATIVE.resolveResourceURI(base, resource));
            }

            private URI confine(final URI uri) {
                if (uri == null || "data".equals(uri.getScheme())) {
                    return uri;
                }
                if (folder == null || !"file".equalsIgnoreCase(uri.getScheme()) || uri.getRawAuthority() != null) {
                    return null;
                }
                try {
                    return Path.of(uri).normalize().startsWith(folder) ? uri : null;
                } catch (final IllegalArgumentException _) {
                    return null;
                }
            }
        };
    }

    /** Whether a file of this name is a kind of picture the preview shows. */
    private static boolean shown(final String name) {
        final String ext = extension(name);
        return RASTER.contains(ext) || ext.equals(SVG);
    }

    private static String extension(final String name) {
        final int dot = name.lastIndexOf('.');
        final int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        return dot <= slash ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static Picture unreadable(final Key key, final Throwable e) {
        return new Picture.Unavailable("cannot read " + key.file().getFileName() + ": "
                + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
    }

    /** A PNG, JPEG or GIF is shown as it is: only its size is read, from its header. */
    private static Picture rasterSize(final Path file) throws IOException {
        return Mapped.read(file, m -> {
            try (final ImageInputStream in = new MemoryCacheImageInputStream(m.stream())) {
                final Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
                if (!readers.hasNext()) {
                    return new Picture.Unavailable(file.getFileName() + " is not a picture comando can read");
                }
                final ImageReader r = readers.next();
                try {
                    r.setInput(in, true, true);
                    return new Picture.Ready(file, r.getWidth(0), r.getHeight(0));
                } finally {
                    r.dispose();
                }
            }
        });
    }

    /** The drawing's file in the cache: one per SVG as it is on disk now, at this scale. */
    private static String cacheName(final Key key) {
        try {
            final MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update((key.file().toAbsolutePath() + "|" + key.modified() + "|" + key.size() + "|"
                    + SCALE).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(sha.digest(), 0, 16) + ".png";
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing", e);
        }
    }

    /**
     * Reads {@code key}'s picture and tells whoever waits. An error, such as a picture too large for the memory, is the
     * picture's answer too, so it is not read again and again, and still ends the reading thread.
     */
    private void read(final Key key) {
        try {
            read.put(key, load(key));
        } catch (final Error e) {
            read.put(key, unreadable(key, e));
            throw e;
        } finally {
            waiting.finish(key);
        }
    }

    private Picture load(final Key key) {
        final Path file = key.file();
        final String name = file.getFileName().toString();
        if (key.size() > MAX_BYTES) {
            return new Picture.Unavailable(name + " is over " + MAX_BYTES / (1024 * 1024) + " MB");
        }
        try {
            return extension(name).equals(SVG) ? drawSvg(key) : rasterSize(file);
        } catch (final IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "picture not shown [file=" + file + ']', e);
            return unreadable(key, e);
        }
    }

    /**
     * An SVG is drawn once into a PNG in the cache, twice as large as it is shown; what it names outside its folder is
     * not loaded.
     */
    private Picture drawSvg(final Key key) throws IOException {
        if (cache == null) {
            return new Picture.Unavailable("SVG pictures are not drawn here");
        }
        final Path png = cache.resolve(cacheName(key));
        final LoaderContext context = LoaderContext.builder().externalResourcePolicy(beside(key.file())).build();
        final SVGDocument doc = Mapped.read(key.file(), m -> new SVGLoader().load(m.stream(), key.file().toUri(),
                context));
        if (doc == null) {
            return new Picture.Unavailable(key.file().getFileName() + " is not an SVG comando can read");
        }
        final FloatSize size = doc.size();
        final double w = size.width > 0 ? size.width : DEFAULT_SIDE;
        final double h = size.height > 0 ? size.height : DEFAULT_SIDE;
        final double fit = Math.min(1.0, MAX_SIDE / Math.max(w, h));
        final int width = Math.max(1, (int) Math.round(w * fit));
        final int height = Math.max(1, (int) Math.round(h * fit));
        if (!Files.isRegularFile(png)) {
            final BufferedImage image = new BufferedImage(width * SCALE, height * SCALE, BufferedImage.TYPE_INT_ARGB);
            final Graphics2D g = image.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
                g.scale(SCALE * fit, SCALE * fit);
                doc.render((Component) null, g, new ViewBox(0, 0, (float) w, (float) h));
            } finally {
                g.dispose();
            }
            Files.createDirectories(cache);
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ImageIO.write(image, "png", bytes);
            AtomicFiles.write(png, bytes.toByteArray());
        }
        return new Picture.Ready(png, width, height);
    }

    /** What the preview can show for a picture. */
    public sealed interface Picture {
        /** The file to show, a PNG drawn from an SVG or the picture itself, with the size to show it at, in points. */
        record Ready(Path file, int width, int height) implements Picture {
        }

        /** Being read; the caller hears when it is ready. */
        record Pending() implements Picture {
        }

        /** Not shown, and why. */
        record Unavailable(String why) implements Picture {
        }
    }

    /** A picture as it is on disk now: a change to the file is a new key. */
    private record Key(Path file, long modified, long size) {
    }
}
