package dev.marregui.comando.ui.kit.desktop;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.ui.kit.text.NoteLinks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// [Links] follows a link from rendered text to the browser, a file at a heading, or a note.
/// - A web address goes to the browser.
/// - A file link resolves against the page's folder and opens at its heading.
/// - What names no file on this machine is not followed.
/// - A note link is looked for off the EDT; it opens the file it resolves to on the EDT, or tells that none was
///   found.
/// - A session's links resolve against its folder; a link's heading is its fragment as written.
class LinksTest {

    private final List<String> opened = new CopyOnWriteArrayList<>();
    private final List<String> browsed = new CopyOnWriteArrayList<>();
    private final List<String> told = new CopyOnWriteArrayList<>();
    @TempDir
    Path repo;

    @BeforeEach
    void install() {
        Links.install((f, heading) -> opened.add(f + (heading == null ? "" : " at " + heading)), told::add,
                session -> session.equals("work") ? repo : null);
        Links.browseWith(browsed::add);
        Links.browsePagesWith(page -> browsed.add(page.toString()));
    }

    @AfterEach
    void uninstall() {
        Links.install((_, _) -> {
        }, _ -> {
        }, _ -> null);
        Links.browseWith(Browser::open);
        Links.browsePagesWith(Browser::openFile);
    }

    /// An `https` link is handed to the browser and opens no file.
    @Test
    void aWebAddressGoesToTheBrowser() {
        assertThat(Links.open("https://example.org/x", null)).isTrue();
        assertThat(browsed).containsExactly("https://example.org/x");
        assertThat(opened).isEmpty();
    }

    /// A link to a local HTML page, `.html` or `.htm` in any letter case, opens in a panel, where it renders, and not
    /// in the browser.
    @Test
    void aLocalPageOpensInAPanel() {
        assertThat(Links.open("harness/20-icons.html", Path.of("/kb"))).isTrue();
        assertThat(Links.open("OLD.HTM", Path.of("/kb"))).isTrue();
        assertThat(opened).containsExactly("/kb/harness/20-icons.html", "/kb/OLD.HTM");
        assertThat(browsed).isEmpty();
        assertThat(Links.isPage(Path.of("/kb/notes.md"))).isFalse();
        assertThat(Links.isPage(Path.of("/"))).as("no file name").isFalse();
    }

    /// A relative link resolves against the folder, `..` included, and opens at its fragment kept percent-encoded; a
    /// file of any kind is opened.
    @Test
    void aFileIsReadFromTheFolderAndOpensAtItsHeading() {
        assertThat(Links.open("../ALPHA.md#caf%C3%A9", Path.of("/kb/claude"))).isTrue();
        assertThat(Links.open("build.gradle.kts", Path.of("/kb/claude"))).as("a file of any kind").isTrue();
        assertThat(opened).containsExactly("/kb/ALPHA.md at caf%C3%A9", "/kb/claude/build.gradle.kts");
    }

    /// A `mailto` link, a relative link with no folder, a folder and a `file` URI naming another host return false
    /// and open nothing.
    @Test
    void whatNamesNoFileIsNotFollowed() {
        assertThat(Links.open("mailto:a@b.c", Path.of("/kb"))).isFalse();
        assertThat(Links.open("notes.md", null)).as("relative to nothing").isFalse();
        assertThat(Links.open("docs/", Path.of("/kb"))).as("a folder").isFalse();
        assertThat(Links.open("file://host/a.md", Path.of("/kb"))).as("another machine").isFalse();
        assertThat(opened).isEmpty();
        assertThat(browsed).isEmpty();
    }

    /// A [NoteLinks] href for a note whose front matter name matches a file in the session's repository opens that
    /// file at the heading, and the opener runs on the EDT.
    @Test
    void aNoteOpensTheFileItResolvesToOnTheEdt() throws Exception {
        Files.createDirectories(repo.resolve(".git"));
        Files.writeString(Files.createDirectories(repo.resolve("MEMORY")).resolve("project_current_lane.md"),
                "---\nname: project-current-lane\n---\nLane\n");
        final List<Boolean> onEdt = new CopyOnWriteArrayList<>();
        SwingUtilities.invokeAndWait(
                () -> Links.open(NoteLinks.href("project-current-lane", "rules"), Links.folderOf("work"),
                (f, heading) -> {
                    onEdt.add(SwingUtilities.isEventDispatchThread());
                    opened.add(f + " at " + heading);
                }));
        await().atMost(Duration.ofSeconds(5)).until(() -> !opened.isEmpty());
        assertThat(opened).containsExactly(repo.resolve("MEMORY/project_current_lane.md") + " at rules");
        assertThat(onEdt).containsExactly(true);
    }

    /// The folder of a note link followed on the EDT is read by another thread, both to look for the file and to name
    /// the folder it was not found under: a repository's files take longer to walk than a frame.
    @Test
    void aNoteIsLookedForOffTheEdt() throws Exception {
        final List<Boolean> onEdt = new CopyOnWriteArrayList<>();
        final Path folder = (Path) Proxy.newProxyInstance(LinksTest.class.getClassLoader(), new Class<?>[]{Path.class},
                (_, method, args) -> {
                    onEdt.add(SwingUtilities.isEventDispatchThread());
                    try {
                        return method.invoke(repo, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        SwingUtilities.invokeAndWait(() -> Links.open(NoteLinks.href("no-such-note", null), folder));
        await().atMost(Duration.ofSeconds(5)).until(() -> !told.isEmpty());
        assertThat(onEdt).as("the folder's reads on the EDT").isNotEmpty().containsOnly(false);
    }

    /// A note link that resolves to an HTML page goes to the opener, not to the browser.
    @Test
    void aNoteThatNamesAPageOpensInAPanel() throws Exception {
        Files.createDirectories(repo.resolve(".git"));
        final Path page = Files.writeString(Files.createDirectories(repo.resolve("harness")).resolve("report.html"),
                "<p>r</p>");
        SwingUtilities.invokeAndWait(() -> Links.open(NoteLinks.href("report.html", null), Links.folderOf("work")));
        await().atMost(Duration.ofSeconds(5)).until(() -> !opened.isEmpty());
        assertThat(opened).containsExactly(page.toString());
        assertThat(browsed).isEmpty();
    }

    /// A note href that resolves to no file tells the user `No file for [[name]] under …` and opens nothing.
    @Test
    void aNoteThatNamesNoFileIsTold() throws Exception {
        SwingUtilities.invokeAndWait(() -> Links.open(NoteLinks.href("no-such-note", null), repo));
        await().atMost(Duration.ofSeconds(5)).until(() -> !told.isEmpty());
        assertThat(told.getFirst()).startsWith("No file for [[no-such-note]] under ");
        assertThat(opened).isEmpty();
    }

    /// [Links#folderOf] returns the folder the resolver gives a session, and null for an unknown or empty session.
    @Test
    void aSessionsLinksAreReadFromItsFolder() {
        assertThat(Links.folderOf("work")).isEqualTo(repo);
        assertThat(Links.folderOf("other")).isNull();
        assertThat(Links.folderOf("")).isNull();
    }

    /// A null session, as a panel without one has, has no folder and never reaches the resolver.
    @Test
    void aNullSessionHasNoFolder() {
        assertThat(Links.folderOf(null)).isNull();
    }

    /// [Links#heading] returns the text after `#`, spaces in the file name included; no `#`, or nothing after it,
    /// means the top and returns null.
    @Test
    void aLinksHeadingIsWhatFollowsTheHashAsWritten() {
        assertThat(Links.heading("setup.md#2-install")).isEqualTo("2-install");
        assertThat(Links.heading("my notes.md#top")).isEqualTo("top");
        assertThat(Links.heading("setup.md")).isNull();
        assertThat(Links.heading("setup.md#")).as("no heading: the top").isNull();
    }
}
