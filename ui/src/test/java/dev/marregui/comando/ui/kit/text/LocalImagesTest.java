package dev.marregui.comando.ui.kit.text;

import com.sun.net.httpserver.HttpServer;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.spi.IIORegistry;
import javax.imageio.spi.ImageReaderSpi;
import javax.imageio.stream.ImageInputStream;

import com.github.weisj.jsvg.parser.resources.ResourcePolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// [LocalImages] shows the pictures a document links to from this machine only, never from the network.
/// - An image link resolves beside the document, in any folder, or by its full path; remote, data, unknown kinds and
///   folders do not.
/// - PNG, JPEG and GIF show as they are at their own size.
/// - An SVG loads only files in its folder and embedded data, and fetches nothing from the network.
/// - An SVG is drawn once into the cache at twice its size, and again when it changes.
/// - An SVG without a size takes its view box; a huge one is drawn smaller, keeping its shape.
/// - What cannot be shown says why, a picture whose reading ends in an error too.
class LocalImagesTest {

    private static final String SQUARE = """
            <svg xmlns="http://www.w3.org/2000/svg" width="120" height="60" viewBox="0 0 120 60">
              <rect x="0" y="0" width="120" height="60" fill="#ff0000"/>
            </svg>
            """;

    private final List<LocalImages> made = new CopyOnWriteArrayList<>();
    @TempDir
    Path dir;

    @AfterEach
    void close() {
        made.forEach(LocalImages::close);
    }

    /// [LocalImages#resolve] accepts relative paths with `./`, `..`, percent-encoded or literal spaces and a fragment,
    /// absolute paths and local `file` URIs; it refuses `http`, scheme-relative, remote `file`, `data`, WebP, Markdown,
    /// a trailing slash, the root, an empty link, and a relative link with no document folder.
    @Test
    void anImageLinkNamesAFileBesideTheDocumentInAnyFolderOrByItsFullPath() {
        final Path doc = Path.of("/kb/notes");
        assertThat(LocalImages.resolve(doc, "chart.png")).contains(Path.of("/kb/notes/chart.png"));
        assertThat(LocalImages.resolve(doc, "./images/chart.PNG")).contains(Path.of("/kb/notes/images/chart.PNG"));
        assertThat(LocalImages.resolve(doc, "img/sub/flow.svg")).contains(Path.of("/kb/notes/img/sub/flow.svg"));
        assertThat(LocalImages.resolve(doc, "../shared/logo.jpeg")).contains(Path.of("/kb/shared/logo.jpeg"));
        assertThat(LocalImages.resolve(doc, "assets/My%20Chart.jpg"))
                .contains(Path.of("/kb/notes/assets/My Chart.jpg"));
        assertThat(LocalImages.resolve(doc, "my chart.gif")).as("an angle-bracket destination keeps its spaces")
                .contains(Path.of("/kb/notes/my chart.gif"));
        assertThat(LocalImages.resolve(doc, "/abs/pic.png")).contains(Path.of("/abs/pic.png"));
        assertThat(LocalImages.resolve(doc, "file:///abs/pic.svg")).contains(Path.of("/abs/pic.svg"));
        assertThat(LocalImages.resolve(doc, "chart.png#zoom")).contains(Path.of("/kb/notes/chart.png"));

        assertThat(LocalImages.resolve(doc, "https://example.org/chart.png")).as("never the network").isEmpty();
        assertThat(LocalImages.resolve(doc, "http://127.0.0.1/chart.png")).isEmpty();
        assertThat(LocalImages.resolve(doc, "//example.org/chart.png")).as("a scheme-relative address").isEmpty();
        assertThat(LocalImages.resolve(doc, "file://fileserver/share/chart.png"))
                .as("a file on another machine").isEmpty();
        assertThat(LocalImages.resolve(doc, "data:image/png;base64,AAAA")).isEmpty();
        assertThat(LocalImages.resolve(doc, "photo.webp")).as("a kind Swing cannot show").isEmpty();
        assertThat(LocalImages.resolve(doc, "notes.md")).isEmpty();
        assertThat(LocalImages.resolve(doc, "folder.png/")).isEmpty();
        assertThat(LocalImages.resolve(doc, "/..")).as("the root names no file").isEmpty();
        assertThat(LocalImages.resolve(null, "chart.png")).as("relative to nothing").isEmpty();
        assertThat(LocalImages.resolve(null, "/abs/chart.png")).contains(Path.of("/abs/chart.png"));
        assertThat(LocalImages.resolve(doc, "")).isEmpty();
    }

    /// A PNG, a JPEG and a GIF are ready as the original file with their pixel size.
    @Test
    void aPngJpegOrGifIsShownAsItIsAtItsOwnSize() throws Exception {
        final LocalImages images = images(null);
        final Path png = png("images/chart.png", 640, 480);
        assertThat(read(images, png)).isEqualTo(new LocalImages.Picture.Ready(png, 640, 480));
        final Path jpg = dir.resolve("photo.jpg");
        ImageIO.write(new BufferedImage(30, 20, BufferedImage.TYPE_INT_RGB), "jpg", jpg.toFile());
        assertThat(read(images, jpg)).isEqualTo(new LocalImages.Picture.Ready(jpg, 30, 20));
        final Path gif = dir.resolve("anim.gif");
        ImageIO.write(new BufferedImage(8, 9, BufferedImage.TYPE_BYTE_INDEXED), "gif", gif.toFile());
        assertThat(read(images, gif)).isEqualTo(new LocalImages.Picture.Ready(gif, 8, 9));
    }

    /// Where the library's own policy resolves `//host` to a remote file, [LocalImages#beside] refuses other machines,
    /// web addresses, paths that climb out of the SVG's folder and absolute paths, and allows files under it and
    /// `data:`.
    @Test
    void anSvgLoadsOnlyFilesInItsFolderAndEmbeddedData() {
        final Path svg = Path.of("/kb/notes/img/flow.svg");
        final URI base = svg.toUri();
        assertThat(ResourcePolicy.ALLOW_RELATIVE.resolveResourceURI(base, "//host/x.png"))
                .as("the library's policy alone")
                .hasToString("file://host/x.png");
        final ResourcePolicy beside = LocalImages.beside(svg);
        assertThat(beside.resolveResourceURI(base, "//host/x.png")).as("another machine").isNull();
        assertThat(beside.resolveResourceURI(base, "file://host/x.png")).isNull();
        assertThat(beside.resolveResourceURI(base, "https://example.org/x.png")).isNull();
        assertThat(beside.resolveResourceURI(base, "../../secret.png")).as("outside its folder").isNull();
        assertThat(beside.resolveResourceURI(base, "/etc/x.png")).isNull();
        assertThat(beside.resolveResourceURI(base, "logo.png")).isEqualTo(Path.of("/kb/notes/img/logo.png").toUri());
        assertThat(beside.resolveResourceURI(base, "parts/a.png"))
                .isEqualTo(Path.of("/kb/notes/img/parts/a.png").toUri());
        assertThat(beside.resolveResourceURI(base, "data:image/png;base64,AAAA")).isNotNull();
    }

    /// A 120×60 SVG is ready at that size from a 240×120 PNG in the cache, shown at once when asked again, and redrawn
    /// in its new colour after the file changes on disk, leaving no temporary files.
    @Test
    void anSvgIsDrawnOnceIntoTheCacheTwiceAsLargeAndAgainWhenItChanges() throws Exception {
        final Path cache = dir.resolve("cache");
        final LocalImages images = images(cache);
        final Path flow = svg("img/flow.svg", SQUARE);
        final LocalImages.Picture p = read(images, flow);
        assertThat(p).isInstanceOfSatisfying(LocalImages.Picture.Ready.class, r -> {
            assertThat(r.width()).isEqualTo(120);
            assertThat(r.height()).isEqualTo(60);
            assertThat(r.file().getParent()).isEqualTo(cache);
            final BufferedImage drawn = readImage(r.file());
            assertThat(drawn.getWidth()).as("drawn at twice its size").isEqualTo(240);
            assertThat(drawn.getHeight()).isEqualTo(120);
            assertThat(new Color(drawn.getRGB(120, 60), true)).as("what the SVG draws").isEqualTo(Color.RED);
        });
        assertThat(images.picture(flow, () -> { })).as("known: shown at once").isEqualTo(p);
        assertThat(pngsIn(cache)).hasSize(1);

        Files.writeString(flow, SQUARE.replace("#ff0000", "#0000ff"));
        Files.setLastModifiedTime(flow, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        final LocalImages.Picture again = read(images, flow);
        assertThat(again).as("changed on disk: drawn again").isNotEqualTo(p)
                .isInstanceOfSatisfying(LocalImages.Picture.Ready.class,
                        r -> assertThat(new Color(readImage(r.file()).getRGB(120, 60), true)).isEqualTo(Color.BLUE));
        try (final var files = Files.list(cache)) {
            assertThat(files.map(f -> f.getFileName().toString())).as("no temporary files left")
                    .allMatch(n -> n.endsWith(".png") && !n.startsWith("."));
        }
    }

    /// An SVG with only a view box takes the view box's size; a 40000×20000 one is capped at [LocalImages#MAX_SIDE]
    /// with its 2:1 shape kept.
    @Test
    void anSvgWithoutASizeTakesItsViewBoxAndAHugeOneIsDrawnSmaller() throws Exception {
        final LocalImages images = images(dir.resolve("cache"));
        final Path viewBox =
                svg("viewbox.svg",
                        "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 400 100\">"
                        + "<rect width=\"400\" height=\"100\"/></svg>");
        assertThat(read(images, viewBox)).isInstanceOfSatisfying(LocalImages.Picture.Ready.class, r -> {
            assertThat(r.width()).isEqualTo(400);
            assertThat(r.height()).isEqualTo(100);
        });
        final Path huge =
                svg("huge.svg",
                        "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"40000\" height=\"20000\">"
                        + "<rect width=\"40000\" height=\"20000\"/></svg>");
        assertThat(read(images, huge)).isInstanceOfSatisfying(LocalImages.Picture.Ready.class, r -> {
            assertThat(r.width()).isEqualTo(LocalImages.MAX_SIDE);
            assertThat(r.height()).as("the shape kept").isEqualTo(LocalImages.MAX_SIDE / 2);
        });
    }

    /// A missing file, text named `.png`, a broken SVG, a file over [LocalImages#MAX_BYTES], and an SVG with no cache
    /// are each unavailable with a reason naming the file or the limit.
    @Test
    void whatCannotBeShownSaysWhy() throws Exception {
        final LocalImages images = images(dir.resolve("cache"));
        assertThat(images.picture(dir.resolve("missing.png"), () -> { }))
                .isEqualTo(new LocalImages.Picture.Unavailable("no such file: missing.png"));
        final Path notPng = svg("fake.png", "this is text, not a picture");
        assertThat(read(images, notPng)).isInstanceOfSatisfying(LocalImages.Picture.Unavailable.class,
                u -> assertThat(u.why()).isEqualTo("fake.png is not a picture comando can read"));
        final Path broken = svg("broken.svg", "<svg xmlns=\"http://www.w3.org/2000/svg\"><rect");
        assertThat(read(images, broken)).isInstanceOf(LocalImages.Picture.Unavailable.class);
        final Path big = dir.resolve("big.png");
        try (final RandomAccessFile f = new RandomAccessFile(big.toFile(), "rw")) {
            f.setLength(LocalImages.MAX_BYTES + 1);
        }
        assertThat(read(images, big)).isEqualTo(new LocalImages.Picture.Unavailable("big.png is over 32 MB"));
        assertThat(read(images(null), svg("nocache.svg", SQUARE))).as("no cache to draw into")
                .isEqualTo(new LocalImages.Picture.Unavailable("SVG pictures are not drawn here"));
    }

    /// A picture whose decoder runs out of memory: whoever asked still hears, the picture is unavailable with the
    /// reason and is not read again, and the next picture is read as ever.
    @Test
    void aPictureWhoseReadingEndsInAnErrorIsUnavailableAndNotLeftPending() throws Exception {
        final LocalImages images = images(dir.resolve("cache"));
        final Path huge = svg("huge.png", OutOfMemoryReader.MAGIC);
        final OutOfMemoryReader reader = new OutOfMemoryReader();
        IIORegistry.getDefaultInstance().registerServiceProvider(reader);
        try {
            assertThat(read(images, huge)).isEqualTo(
                    new LocalImages.Picture.Unavailable("cannot read huge.png: no memory for it"));
        } finally {
            IIORegistry.getDefaultInstance().deregisterServiceProvider(reader);
        }
        final Path png = png("after.png", 7, 5);
        assertThat(read(images, png)).isEqualTo(new LocalImages.Picture.Ready(png, 7, 5));
    }

    /// An SVG that imports CSS and references images, uses and paints on a loopback server is still drawn, and the
    /// server receives no request.
    @Test
    void anSvgLoadsWhatIsBesideItAndNothingFromTheNetwork() throws Exception {
        final List<String> requests = new CopyOnWriteArrayList<>();
        final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try {
            final String web = "http://127.0.0.1:" + server.getAddress().getPort();
            png("beside.png", 10, 10);
            final Path page = svg("page.svg", """
                    <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" \
                    width="100" height="100">
                      <style>@import url(%1$s/imported.css);</style>
                      <image href="%1$s/remote.png" width="50" height="50"/>
                      <image xlink:href="%1$s/old-style.png" width="50" height="50"/>
                      <use href="%1$s/shapes.svg#dot"/>
                      <rect width="10" height="10" fill="url(%1$s/paint.svg#p)"/>
                      <image href="beside.png" x="50" y="50" width="10" height="10"/>
                    </svg>
                    """.formatted(web));
            assertThat(read(images(dir.resolve("cache")), page)).as("drawn, without what it names on the network")
                    .isInstanceOf(LocalImages.Picture.Ready.class);
            assertThat(requests).as("nothing is fetched from the network").isEmpty();
        } finally {
            server.stop(0);
        }
    }

    /** The picture once read: asks, waits for the reading thread, asks again. */
    private static LocalImages.Picture read(final LocalImages images, final Path file) throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        final LocalImages.Picture first = images.picture(file, done::countDown);
        if (!(first instanceof LocalImages.Picture.Pending)) {
            return first;
        }
        assertThat(done.await(10, TimeUnit.SECONDS)).as("the asker hears when it is read").isTrue();
        return images.picture(file, () -> { });
    }

    private static BufferedImage readImage(final Path file) {
        try {
            return ImageIO.read(file.toFile());
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Path> pngsIn(final Path dir) throws Exception {
        try (final var files = Files.list(dir)) {
            return files.filter(f -> f.getFileName().toString().endsWith(".png")).toList();
        }
    }

    private LocalImages images(final Path cache) {
        final LocalImages i = new LocalImages(cache);
        made.add(i);
        return i;
    }

    private Path png(final String name, final int w, final int h) throws Exception {
        final Path file = dir.resolve(name);
        Files.createDirectories(file.getParent());
        ImageIO.write(new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), "png", file.toFile());
        return file;
    }

    private Path svg(final String name, final String body) throws Exception {
        final Path file = dir.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, body);
        return file;
    }

    /** A decoder that runs out of memory on a file that starts with {@link #MAGIC}, and takes no other. */
    private static final class OutOfMemoryReader extends ImageReaderSpi {
        static final String MAGIC = "too large a picture";

        @Override
        public boolean canDecodeInput(final Object source) throws IOException {
            final ImageInputStream in = (ImageInputStream) source;
            in.mark();
            try {
                final byte[] head = new byte[MAGIC.length()];
                if (in.read(head) == head.length && MAGIC.equals(new String(head, StandardCharsets.US_ASCII))) {
                    throw new OutOfMemoryError("no memory for it");
                }
                return false;
            } finally {
                in.reset();
            }
        }

        @Override
        public ImageReader createReaderInstance(final Object extension) {
            throw new UnsupportedOperationException("it decodes nothing");
        }

        @Override
        public String getDescription(final Locale locale) {
            return "a decoder that runs out of memory";
        }
    }
}
