package dev.marregui.comando.app;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.claude.KitJson;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.KitRoot;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.testkit.Await;

import static org.assertj.core.api.Assertions.assertThat;

/// The data root's files: settings, panels and their text, the folders of the folder tabs (Kit, Brain, Scratchpad) and
/// the secret store behind the connections.
class StoreTest {

    private static final Path CLAUDE_DIR = Path.of("/home/u/.claude");

    @TempDir
    Path home;

    /// A data root with no files starts with the default connection and one welcome panel bound to it, and writes
    /// `connections.json` and `panels.json`.
    @Test
    void freshRootGetsDefaultsAndWritesThem() {
        Store.Loaded loaded;
        try (final Store store = new Store(home)) {
            loaded = store.load();
            assertThat(store.load(loaded.panels().getFirst().id())).contains("Welcome to comando");
        }
        assertThat(loaded.connections()).extracting(ConnectionSpec::name).containsExactly("local cdb");
        assertThat(loaded.panels()).singleElement().extracting(PanelState::connection).isEqualTo("local cdb");
        assertThat(home.resolve("connections.json")).exists();
        assertThat(home.resolve("panels.json")).exists();
    }

    /// When a settings file cannot be replaced, here `sessions.json` blocked by a non-empty directory, the save posts a
    /// notice naming the file.
    @Test
    void aSettingsFileThatCannotBeWrittenIsTold() throws Exception {
        final List<String> notices = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onNotice(notices::add);
            store.load();
            store.saveNow().get(5, TimeUnit.SECONDS); // what loading wrote is on disk before the file is replaced
            // a non-empty directory where sessions.json goes: the replacing move cannot remove it
            Files.deleteIfExists(home.resolve("sessions.json"));
            Files.createDirectories(home.resolve("sessions.json"));
            Files.writeString(home.resolve("sessions.json").resolve("keep"), "x");
            store.saveSessions(List.of(SessionSpec.imported("eden", "/w", "abc")));
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(notices).anyMatch(n -> n.startsWith("Cannot write sessions.json"));
    }

    /// A session's unread mark outlives a restart, and a file written before the mark reads as read.
    @Test
    void theUnreadMarkRoundTripsAndAFileWithoutItReadsAsRead() throws Exception {
        try (final Store store = new Store(home)) {
            store.load();
            store.saveSessions(List.of(SessionSpec.fresh("read", "/w"),
                    SessionSpec.fresh("done", "/w").withUnread(1L)));
        }
        try (final Store store = new Store(home)) {
            assertThat(store.load().sessions()).extracting(SessionSpec::unread).containsExactly(false, true);
        }

        Files.writeString(home.resolve("sessions.json"),
                "{\"version\":1,\"sessions\":[{\"name\":\"old\",\"workDir\":\"/tmp\",\"model\":\"\",\"effort\":\"\","
                        + "\"budgetUsd\":0.0,\"claudeSessionId\":\"\",\"startMode\":\"NEW\"}]}");
        try (final Store store = new Store(home)) {
            assertThat(store.load().sessions()).singleElement().extracting(SessionSpec::unread).isEqualTo(false);
        }
    }

    /// Connections, sessions, the panel bound to them and the panel's text survive a close and a fresh load unchanged.
    @Test
    void roundTripOfSpecsBindingsAndText() {
        final PanelId id = new PanelId("p-1");
        try (final Store store = new Store(home)) {
            store.load();
            store.saveConnections(List.of(new ConnectionSpec("lab", "10.0.0.2", 8812, "qdb", "admin", "pw", true)));
            store.saveSessions(List.of(SessionSpec.imported("eden", "/w", "abc")));
            store.savePanels(List.of(new PanelState(id, "work", "lab", "eden")), List.of());
            store.changed(id, "SELECT 42;");
        }
        try (final Store store = new Store(home)) {
            final Store.Loaded loaded = store.load();
            assertThat(loaded.connections()).singleElement().extracting(ConnectionSpec::prod).isEqualTo(true);
            assertThat(loaded.sessions()).singleElement().extracting(SessionSpec::claudeSessionId).isEqualTo("abc");
            assertThat(loaded.panels()).containsExactly(new PanelState(id, "work", "lab", "eden"));
            assertThat(store.load(id)).isEqualTo("SELECT 42;");
        }
    }

    /// A panel on the right-hand side comes back there, open or closed, and a preview tab is not kept; `panels.json`
    /// names the side only for a panel on it, at the same version.
    @Test
    void theSideRoundTripsAndAPreviewIsNotKept() throws Exception {
        final PanelState main = new PanelState(new PanelId("main"), "main", "", "");
        final PanelState side = new PanelState(new PanelId("side"), "side", "", "", false, true, false);
        final PanelState preview = new PanelState(new PanelId("hit"), "hit", "", "", false, false, true);
        final PanelState shut = new PanelState(new PanelId("shut"), "shut", "", "", false, true, false);
        try (final Store store = new Store(home)) {
            store.load();
            store.savePanels(List.of(main, side, preview), List.of(shut));
        }
        final JsonNode written = Json.readTree(Files.readString(home.resolve("panels.json")));
        assertThat(written.path("version").asInt()).isEqualTo(1);
        final List<String> ids = new ArrayList<>();
        final List<Boolean> sides = new ArrayList<>();
        written.path("panels").forEach(n -> {
            ids.add(n.path("id").asString());
            sides.add(n.has("side") ? n.path("side").asBoolean() : null);
        });
        assertThat(ids).as("no preview").containsExactly("main", "side", "shut");
        assertThat(sides).as("no key for the main tabs").containsExactly(null, true, true);
        try (final Store store = new Store(home)) {
            final Store.Loaded loaded = store.load();
            assertThat(loaded.panels()).containsExactly(main, side);
            assertThat(loaded.closed()).containsExactly(shut);
        }
    }

    /// A `panels.json` written before the right-hand side reads every panel as one of the main tabs, and one whose
    /// open panels are all on the side gives the first back to the main tabs, which keep one panel at least.
    @Test
    void aPanelWithoutTheSideKeyIsOneOfTheMainTabs() throws Exception {
        Files.writeString(home.resolve("connections.json"), "[]");
        Files.writeString(home.resolve("sessions.json"), "[]");
        Files.writeString(home.resolve("panels.json"), "[{\"id\":\"a\",\"title\":\"t\",\"content\":\"x\"}]");
        try (final Store store = new Store(home)) {
            assertThat(store.load().panels()).containsExactly(new PanelState(new PanelId("a"), "t", "", ""));
        }

        Files.writeString(home.resolve("panels.json"),
                "[{\"id\":\"a\",\"title\":\"t\",\"content\":\"x\",\"side\":true},"
                        + "{\"id\":\"b\",\"title\":\"u\",\"content\":\"y\",\"side\":true}]");
        try (final Store store = new Store(home)) {
            assertThat(store.load().panels()).extracting(PanelState::side).containsExactly(false, true);
        }
    }

    /// A file written through the store lands whole, in a folder created if it is gone, and a second write replaces it,
    /// leaving no temporary file beside it.
    @Test
    void aFileIsWrittenWholeOnTheWritersThreadEvenWhereItsFolderIsGone() throws Exception {
        final Path file = home.resolve("repo/docs/gone/a.md");
        try (final Store store = new Store(home)) {
            assertThat(store.write(file, "# a\n").get(10, TimeUnit.SECONDS)).as("written").isNull();
            assertThat(Files.readString(file)).isEqualTo("# a\n");
            assertThat(store.write(file, "# b\n").get(10, TimeUnit.SECONDS)).isNull();
            assertThat(Files.readString(file)).isEqualTo("# b\n");
            assertThat(Files.list(file.getParent())).as("no temporary file left")
                    .extracting(p -> p.getFileName().toString()).containsExactly("a.md");
        }
    }

    /// The folder tabs' folders start as the default, come back as saved with their index, excludes, icon, group and
    /// trash listing, a hand-written entry with only a name and path loads with defaults, an emptied list stays empty,
    /// and an unreadable `folders.json` gives the default and is kept aside.
    @Test
    void theFilesTabsFoldersHaveADefaultAndAreKeptAsSavedEvenEmpty() throws Exception {
        try (final Store store = new Store(home)) {
            assertThat(store.loadFolders(CLAUDE_DIR)).as("no folders.json: the default")
                    .isEqualTo(FolderRoot.defaults(CLAUDE_DIR));
            store.saveFolders(List.of(new FolderRoot("KB", "/kb", "ALPHA.md", List.of("tools")),
                    new FolderRoot("app", "/app", "", List.of())));
        }
        assertThat(Files.readString(home.resolve("folders.json"))).contains("\"index\" : \"ALPHA.md\"", "\"tools\"")
                .doesNotContain("repository");
        try (final Store store = new Store(home)) {
            assertThat(store.loadFolders(CLAUDE_DIR)).as("as saved")
                    .containsExactly(new FolderRoot("KB", "/kb", "ALPHA.md", List.of("tools")),
                            new FolderRoot("app", "/app", "", List.of()));
            store.saveFolders(List.of(new FolderRoot("KB", "/kb", "", List.of(), "knowledge", false, "", "Brain")));
        }
        try (final Store store = new Store(home)) {
            assertThat(store.loadFolders(CLAUDE_DIR)).extracting(FolderRoot::group).as("a group kept (record 98)")
                    .containsExactly("Brain");
            store.saveFolders(List.of());
        }
        try (final Store store = new Store(home)) {
            assertThat(store.loadFolders(CLAUDE_DIR)).as("no folder is a choice").isEmpty();
        }
        Files.writeString(home.resolve("folders.json"), "[{\"name\":\"KB\",\"path\":\"/kb\"}]");
        try (final Store store = new Store(home)) {
            assertThat(store.loadFolders(CLAUDE_DIR)).as("a hand-written entry without index or excludes")
                    .containsExactly(new FolderRoot("KB", "/kb", "", List.of()));
        }
        Files.writeString(home.resolve("folders.json"),
                "[{\"name\":\"Memory\",\"path\":\"/m\",\"icon\":\"memory\",\"readOnly\":true}]");
        try (final Store store = new Store(home)) {
            assertThat(store.loadFolders(CLAUDE_DIR))
                    .as("the icon kept through the folders' rules; an old read-only flag ignored")
                    .containsExactly(new FolderRoot("Memory", "/m", "", List.of(), "memory"));
        }
        Files.writeString(home.resolve("folders.json"),
                "[{\"name\":\"Scratchpad\",\"path\":\"/s\",\"deletable\":true,\"listedIn\":\"ALPHA.md\"}]");
        try (final Store store = new Store(home)) {
            assertThat(store.loadFolders(CLAUDE_DIR)).as("entries that go to the Trash, with their listing file")
                    .containsExactly(new FolderRoot("Scratchpad", "/s", "", List.of(), FolderRoot.FOLDER, true,
                            "ALPHA.md"));
        }
        Files.writeString(home.resolve("folders.json"), "{not json");
        try (final Store store = new Store(home)) {
            assertThat(store.loadFolders(CLAUDE_DIR)).as("unreadable: the default")
                    .isEqualTo(FolderRoot.defaults(CLAUDE_DIR));
        }
        try (final var aside = Files.list(home)) {
            assertThat(aside.map(p -> p.getFileName().toString())).anyMatch(n -> n.startsWith("folders.json.corrupt-"));
        }
    }

    /// `decisions.json`, which earlier releases wrote for the decisions sessions held back and this one no longer
    /// names, is ignored: a start and a save neither read it, nor move it aside, nor delete it, readable or not.
    @Test
    void theDecisionsFileOfAnEarlierComandoIsNeitherReadNorDeleted() throws Exception {
        final String readable =
                "{\"version\":1,\"lastId\":5,\"decisions\":[{\"id\":5,\"session\":\"work\",\"title\":\"Keep it?\","
                + "\"detail\":\"\",\"createdMillis\":1,\"options\":[]}]}";
        for (final String left : List.of(readable,
                "{\"version\": 1, \"lastId\": 5, \"decisions\": [{\"id\": 5, \"session\": ")) {
            final Path older = home.resolve("decisions.json");
            Files.writeString(older, left);
            try (final Store store = new Store(home)) {
                final Store.Loaded loaded = store.load();
                store.saveSessions(loaded.sessions());
            }
            assertThat(Files.readString(older)).as("kept as it was").isEqualTo(left);
            try (final Stream<Path> files = Files.list(home)) {
                assertThat(files.map(p -> p.getFileName().toString())).as("nothing moved aside")
                        .noneMatch(n -> n.startsWith("decisions.json.corrupt-"));
            }
        }
    }

    /// On the first start on a kit's root its folders are put first and recorded, and afterwards they are neither added
    /// again nor kept once the user took them out; a root with no kit adds nothing.
    @Test
    void theKitsFoldersComeFirstAtTheFirstStartOnItsRootAndOnlyThen() throws Exception {
        final Path root = home.resolve("claude/kit");
        final Path memory = Files.createDirectories(root.resolve("BRAIN/MEMORY"));
        final KitRoot kitRoot = new KitRoot(root, Optional.of(new KitRoot.Manifest("k", "BRAIN",
                List.of(new FolderRoot("Memory", "BRAIN/MEMORY", "MEMORY.md", List.of(), "memory")), List.of(),
                List.of(), List.of())),
                home.resolve("claude"));
        final FolderRoot kitMemory = new FolderRoot("Memory", memory.toString(), "MEMORY.md", List.of(), "memory");
        final FolderRoot repo = new FolderRoot("app", "/app", "", List.of());
        Files.writeString(home.resolve("folders.json"), "[{\"name\":\"app\",\"path\":\"/app\",\"repository\":true}]");
        try (final Store store = new Store(home)) {
            assertThat(store.withKitFolders(store.loadFolders(CLAUDE_DIR), kitRoot)).containsExactly(kitMemory, repo);
        }
        try (final Store store = new Store(home)) {
            assertThat(store.loadFolders(CLAUDE_DIR)).as("saved").containsExactly(kitMemory, repo);
            store.saveFolders(List.of(repo));
        }
        try (final Store store = new Store(home)) {
            assertThat(store.withKitFolders(store.loadFolders(CLAUDE_DIR), kitRoot))
                    .as("taken out by the user: stays out").containsExactly(repo);
            assertThat(store.withKitFolders(List.of(repo), KitRoot.plain(root))).as("no kit").containsExactly(repo);
        }
        assertThat(Files.readAllLines(home.resolve("kit-folders")))
                .as("its version, the root, then where the kit put each folder")
                .containsExactly("# comando kit-folders, version 2", root.toString(), "folder\tMemory\t" + memory);
    }

    /// A kit folder never shows at one start to vanish at the next (record 133): the manifest is read by the rules
    /// every folder of the folder tabs meets, so a folder with an icon outside the list is left out at the first start,
    /// named with what is wrong, while the folder beside it shows at both starts.
    @Test
    void aKitFolderTheManifestAcceptsSurvivesTheNextStart() throws Exception {
        final Path root = Files.createDirectories(home.resolve("claude/kit"));
        Files.createDirectories(root.resolve("BRAIN/MEMORY"));
        Files.createDirectories(root.resolve("BRAIN/KB"));
        Files.writeString(root.resolve(KitRoot.FILE), """
                {"kit": 1, "name": "k", "brain": "BRAIN",
                 "folders": [{"name": "Memory", "path": "BRAIN/MEMORY", "index": "MEMORY.md", "icon": "brain", \
                "group": "Brain"},
                             {"name": "KB", "path": "BRAIN/KB", "icon": "knowledge", "group": "Brain"}]}
                """);
        final KitRoot.Manifest manifest = KitJson.read(root.resolve(KitRoot.FILE));
        assertThat(manifest.problems()).singleElement().asString()
                .startsWith("folders[0] (Memory): the icon must be one of");
        final KitRoot kitRoot = new KitRoot(root, Optional.of(manifest), home.resolve("claude"));
        final Path data = Files.createDirectories(home.resolve("data"));
        try (final Store store = new Store(data)) {
            assertThat(store.withKitFolders(store.loadFolders(root), kitRoot)).extracting(FolderRoot::name)
                    .as("first start").containsExactly("KB");
        }
        try (final Store store = new Store(data)) {
            assertThat(store.withKitFolders(store.loadFolders(root), kitRoot)).extracting(FolderRoot::name)
                    .as("second start").containsExactly("KB");
        }
    }

    /// Every store file names its schema's version (record 133): a list file is an object with `version` and its list;
    /// one written before versions, a bare list, reads as version 1; one of a later version is kept as it is, read as
    /// empty, never written over, and the user is told once.
    @Test
    void theStoreFilesAreVersionedAndALaterVersionIsKeptAsItIs() throws Exception {
        try (final Store store = new Store(home)) {
            store.saveSessions(List.of(SessionSpec.fresh("work", "/tmp")));
        }
        final JsonNode written = Json.readTree(Files.readString(home.resolve("sessions.json")));
        assertThat(written.path("version").asInt()).isEqualTo(1);
        assertThat(written.path("sessions").get(0).path("name").asString()).isEqualTo("work");
        assertThat(written.path("sessions").get(0).has("permissionMode")).as("no permission mode is kept (record 7)")
                .isFalse();

        Files.writeString(home.resolve("sessions.json"),
                "[{\"name\":\"old\",\"workDir\":\"/tmp\",\"model\":\"\",\"effort\":\"\","
                + "\"permissionMode\":\"bypassPermissions\",\"addDirs\":[\"/\"],\"budgetUsd\":0.0,"
                + "\"claudeSessionId\":\"\",\"startMode\":\"NEW\"}]");
        try (final Store store = new Store(home)) {
            assertThat(store.load().sessions()).as("a bare list, and its old fields ignored")
                    .containsExactly(SessionSpec.fresh("old", "/tmp"));
        }

        final String later =
                "{\"version\": 2, \"sessions\": [{\"name\": \"new\", \"workDir\": \"/tmp\"}], \"more\": true}";
        Files.writeString(home.resolve("sessions.json"), later);
        final List<String> told = new ArrayList<>();
        try (final Store store = new Store(home)) {
            store.onNotice(told::add);
            assertThat(store.load().sessions()).as("a later version: read as none").isEmpty();
            store.saveSessions(List.of(SessionSpec.fresh("mine", "/tmp")));
        }
        assertThat(Files.readString(home.resolve("sessions.json"))).as("never written over").isEqualTo(later);
        assertThat(told).hasSize(2).first().asString()
                .startsWith("sessions.json is of version 2, written by a later comando; this one reads version 1");
        assertThat(told.get(1)).as("the panels name its sessions: kept too").startsWith("panels.json is kept as it is");
    }

    /// A fresh data home on a kit root shows the kit's folders, the default folder being the kit's own root and so not
    /// counting as the kit already shown.
    @Test
    void aFreshHomeOnAKitRootGetsTheKitsFoldersInsteadOfTheDefault() throws Exception {
        // the default folder is the config folder, which is the kit's own root ("Kit", path "."): it must not count as
        // the kit already shown
        final Path root = Files.createDirectories(home.resolve("claude/kit"));
        final Path memory = Files.createDirectories(root.resolve("BRAIN/MEMORY"));
        final KitRoot kitRoot = new KitRoot(root, Optional.of(new KitRoot.Manifest("k", "BRAIN",
                List.of(new FolderRoot("Kit", ".", "", List.of(), "folder"),
                        new FolderRoot("Memory", "BRAIN/MEMORY", "MEMORY.md", List.of(), "memory")),
                List.of(), List.of(), List.of())), root);
        final FolderRoot kitDir = new FolderRoot("Kit", root.toString(), "", List.of(), "folder");
        final FolderRoot kitMemory = new FolderRoot("Memory", memory.toString(), "MEMORY.md", List.of(), "memory");
        try (final Store store = new Store(home)) {
            assertThat(store.loadFolders(root)).as("no folders file: the default").isEqualTo(FolderRoot.defaults(root));
            assertThat(store.withKitFolders(store.loadFolders(root), kitRoot)).containsExactly(kitDir, kitMemory);
        }
        try (final Store store = new Store(home)) {
            assertThat(store.loadFolders(root)).as("saved").containsExactly(kitDir, kitMemory);
        }
    }

    /// A home that recorded the kit's root while saving no folders file, so the tab showed only the default, gets the
    /// kit's folders at the next start, and a list the user then empties stays empty.
    @Test
    void aHomeTheDefaultHidTheKitFromIsRepairedAtTheNextStart() throws Exception {
        // a fresh home that recorded the root in kit-folders and saved no folders file: the folder tabs would show only
        // "Claude", and no later start would try again
        final Path root = Files.createDirectories(home.resolve("claude/kit"));
        final KitRoot kitRoot = new KitRoot(root, Optional.of(new KitRoot.Manifest("k", "BRAIN",
                List.of(new FolderRoot("Kit", ".", "", List.of(), "folder")), List.of(), List.of(), List.of())), root);
        Files.writeString(home.resolve("kit-folders"), root + "\n");
        try (final Store store = new Store(home)) {
            assertThat(store.withKitFolders(store.loadFolders(root), kitRoot))
                    .containsExactly(new FolderRoot("Kit", root.toString(), "", List.of(), "folder"));
        }
        try (final Store store = new Store(home)) {
            store.saveFolders(List.of());
        }
        try (final Store store = new Store(home)) {
            assertThat(store.withKitFolders(store.loadFolders(root), kitRoot)).as("a list the user emptied stays empty")
                    .isEmpty();
        }
    }

    /// A hand-edited `folders.json` is held to the rules of the folders dialog: duplicate or empty names, relative
    /// paths, an index outside the folder and a missing path are left out, `~` is expanded, and one notice says what
    /// was left out and why.
    @Test
    void aHandEditedFoldersFileMeetsTheDialogsRulesAndSaysWhatItLeftOut() throws Exception {
        Files.writeString(home.resolve("folders.json"), """
                [ {"name":"KB","path":"/kb"}, {"name":"KB","path":"/other"}, {"name":"Rel","path":"../other"},
                  {"name":"","path":"/x"}, {"name":"Out","path":"/o","index":"../up.md"}, \
                {"name":"Home","path":"~/notes"}, {"name":"NoPath"}, null ]
                """);
        final List<String> told = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            final List<FolderRoot> loaded = store.loadFolders(CLAUDE_DIR);
            store.onNotice(told::add);
            assertThat(loaded).extracting(FolderRoot::name).containsExactly("KB", "Home");
            assertThat(loaded.getFirst().path()).isEqualTo("/kb");
            assertThat(loaded.get(1).path()).isEqualTo(System.getProperty("user.home") + "/notes");
        }
        assertThat(told).singleElement().asString()
                .startsWith("folders.json: left out KB (the name is used by another folder); Rel (")
                .contains("a folder without a name (", "Out (the index file must be inside the folder",
                        "NoPath (choose the folder to show)");
    }

    /// A `folders.json` changed by hand is read again and handed to the tab once, while an unchanged file or the
    /// store's own write is not; one that stops reading leaves the tab's folders, posts a notice and is not moved
    /// aside.
    @Test
    void foldersJsonChangedByHandIsReadAgainAndOneThatDoesNotReadStaysWhereItIs() throws Exception {
        final Path json = home.resolve("folders.json");
        Files.writeString(json, "[{\"name\":\"KB\",\"path\":\"/kb\"}]");
        final List<String> told = new CopyOnWriteArrayList<>();
        final List<List<FolderRoot>> read = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.loadFolders(CLAUDE_DIR);
            store.onNotice(told::add);
            store.onFoldersChanged(read::add);
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            assertThat(read).as("unchanged since it was read").isEmpty();

            Files.writeString(json,
                    "[{\"name\":\"KB\",\"path\":\"/kb\",\"index\":\"ALPHA.md\"},{\"name\":\"Notes\",\"path\":\"/n\"}]");
            Files.setLastModifiedTime(json, FileTime.fromMillis(System.currentTimeMillis() + 2_000));
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            assertThat(read).singleElement()
                    .isEqualTo(List.of(new FolderRoot("KB", "/kb", "ALPHA.md", List.of()),
                            new FolderRoot("Notes", "/n", "", List.of())));

            Files.writeString(json, "[{\"name\":");
            Files.setLastModifiedTime(json, FileTime.fromMillis(System.currentTimeMillis() + 4_000));
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            assertThat(read).as("a file half edited keeps the tab's folders").hasSize(1);
            assertThat(told).singleElement().asString().startsWith("folders.json does not read (")
                    .endsWith("); the sidebar keeps its folders");
            assertThat(json).as("not moved aside: the user is editing it").hasContent("[{\"name\":");

            store.saveFolders(List.of(new FolderRoot("Own", "/o", "", List.of())));
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            assertThat(read).as("the store's own write is not a change of the user's").hasSize(1);
        }
    }

    /// The files are still looked at after a look that failed with an unchecked exception, here one of the folders'
    /// listener: the next change of `folders.json` reaches it.
    @Test
    void aLookAtTheFilesThatFailsIsNotTheLast() throws Exception {
        final Path json = home.resolve("folders.json");
        final CountDownLatch first = new CountDownLatch(1);
        final CountDownLatch second = new CountDownLatch(1);
        try (final Store store = new Store(home)) {
            store.onFoldersChanged(folders -> {
                if (folders.getFirst().name().equals("One")) {
                    first.countDown();
                    throw new IllegalStateException("the listener failed");
                }
                second.countDown();
            });
            store.load();
            store.loadFolders(CLAUDE_DIR);
            Files.writeString(json, "[{\"name\":\"One\",\"path\":\"/one\"}]");
            assertThat(first.await(10, TimeUnit.SECONDS)).as("the look that fails").isTrue();
            Files.writeString(json, "[{\"name\":\"Another\",\"path\":\"/another\"}]");
            assertThat(second.await(10, TimeUnit.SECONDS)).as("a later look").isTrue();
        }
    }

    /// A notice raised while loading is kept and delivered to the listener that registers afterwards.
    @Test
    void whatTheStartFoundIsToldWhenTheListenerComesLater() throws Exception {
        Files.writeString(home.resolve("connections.json"), "[]");
        Files.writeString(home.resolve("sessions.json"), "[]");
        Files.writeString(home.resolve("panels.json"),
                "[ {\"id\":\"a\",\"title\":\"notes\",\"file\":\"notes.md\",\"closed\":true} ]");
        final List<String> told = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.load();
            store.onNotice(told::add);
            assertThat(told).singleElement().asString().contains("deleted while comando was closed");
            store.saveFolders(List.of());
        }
    }

    /// A `sessions.json` written before sessions had a checkpoint command loads with the default `/reflect`.
    @Test
    void aSessionsFileFromBeforeTheCheckpointFieldLoadsWithTheDefaultCommand() throws Exception {
        Files.writeString(home.resolve("connections.json"), "[]");
        Files.writeString(home.resolve("sessions.json"),
                "[{\"name\":\"old\",\"workDir\":\"/w\",\"model\":\"\",\"effort\":\"\","
                + "\"permissionMode\":\"\",\"addDirs\":[],\"budgetUsd\":0.0,\"claudeSessionId\":\"\","
                + "\"startMode\":\"NEW\"}]");
        Files.writeString(home.resolve("panels.json"), "[]");
        try (final Store store = new Store(home)) {
            assertThat(store.load().sessions()).extracting(SessionSpec::checkpoint).containsExactly("/reflect");
        }
    }

    /// A panel bound to a connection or session that no longer exists loads unbound.
    @Test
    void bindingsToMissingNamesAreDropped() throws Exception {
        Files.writeString(home.resolve("connections.json"), "[]");
        Files.writeString(home.resolve("sessions.json"), "[]");
        Files.writeString(home.resolve("panels.json"),
                "[{\"id\":\"p\",\"title\":\"t\",\"connection\":\"gone\",\"session\":\"gone\",\"content\":\"x\"}]");
        try (final Store store = new Store(home)) {
            assertThat(store.load().panels()).containsExactly(new PanelState(new PanelId("p"), "t", "", ""));
        }
    }

    /// A session bound to several panels stays with the first and is detached from the others, and one notice names the
    /// session and the detached panels; a list with one binding each is left as it is.
    @Test
    void aSessionBoundToSeveralPanelsKeepsItsFirstAtTheStart() {
        final List<PanelState> panels = List.of(new PanelState(new PanelId("a"), "one", "", "work"),
                new PanelState(new PanelId("b"), "two", "", "work"),
                new PanelState(new PanelId("c"), "three", "", "eden"),
                new PanelState(new PanelId("d"), "four", "", "work"));
        final List<String> unbound = new ArrayList<>();
        assertThat(Store.oneBindingPerSession(panels, unbound)).extracting(PanelState::session)
                .containsExactly("work", "", "eden", "");
        assertThat(unbound).containsExactly("work stays in one; two, four are detached");
        assertThat(Store.oneBindingPerSession(panels.subList(0, 3), new ArrayList<>())).extracting(PanelState::session)
                .containsExactly("work", "", "eden");
    }

    /// A settings file that does not parse loads as empty and is kept aside under a `.corrupt-` name instead of being
    /// overwritten.
    @Test
    void anUnreadableFileIsKeptAsideAndNotOverwritten() throws Exception {
        Files.writeString(home.resolve("connections.json"), "{ this is not json");
        Files.writeString(home.resolve("sessions.json"), "[]");
        try (final Store store = new Store(home)) {
            final Store.Loaded loaded = store.load();
            assertThat(loaded.connections()).isEmpty();
        }
        try (final Stream<Path> files = Files.list(home)) {
            assertThat(files.map(p -> p.getFileName().toString()))
                    .anyMatch(n -> n.startsWith("connections.json.corrupt-"));
        }
    }

    /// Repeated saves leave no `.tmp` file in the data root.
    @Test
    void writesLeaveNoTemporaryFiles() throws Exception {
        try (final Store store = new Store(home)) {
            store.load();
            for (int i = 0; i < 20; i++) {
                store.saveSessions(List.of(SessionSpec.fresh("s" + i, "/w")));
            }
        }
        try (final Stream<Path> files = Files.list(home)) {
            assertThat(files.map(p -> p.getFileName().toString())).noneMatch(n -> n.endsWith(".tmp"));
        }
    }

    /// A start on a `sessions.json` of a later version (a later comando bumped it alone, as record 133 allows per
    /// format) leaves `panels.json`'s bindings to those sessions as they were, so going back to the later comando loses
    /// nothing; the user is told `panels.json` is not written.
    @Test
    void aLaterSessionsFileLeavesThePanelsBindingsAlone() throws Exception {
        final PanelId id = new PanelId("p-1");
        try (final Store store = new Store(home)) {
            store.load();
            store.saveConnections(List.of(new ConnectionSpec("lab", "10.0.0.2", 8812, "qdb", "admin", "", false)));
            store.saveSessions(List.of(SessionSpec.fresh("eden", "/w")));
            store.savePanels(List.of(new PanelState(id, "eden", "lab", "eden")), List.of());
            store.changed(id, "SELECT 42;");
        }
        assertThat(Json.readTree(Files.readString(home.resolve("panels.json"))).path("panels").get(0).path("session")
                .asString()).isEqualTo("eden");
        final ObjectNode later = (ObjectNode) Json.readTree(Files.readString(home.resolve("sessions.json")));
        later.put("version", 2);
        Files.writeString(home.resolve("sessions.json"), Json.pretty(later));

        final List<String> told = new ArrayList<>();
        try (final Store store = new Store(home)) {
            store.onNotice(told::add);
            store.load();
        }
        assertThat(Json.readTree(Files.readString(home.resolve("panels.json"))).path("panels").get(0).path("session")
                .asString())
                .as("the binding to a session of the later file survives the downgrade").isEqualTo("eden");
        assertThat(told).anyMatch(t -> t.startsWith("panels.json is kept as it is"));
    }

    /// A password the secret store refuses to keep (a keychain that says no) stays in `connections.json` rather than
    /// being lost, and loads back, as the store's contract says.
    @Test
    void aPasswordTheSecretStoreRefusesStaysInTheFile() throws Exception {
        final MapSecrets refusing = new MapSecrets() {
            @Override
            public boolean write(final String name, final String password) {
                return false;
            }
        };
        try (final Store store = new Store(home, refusing)) {
            store.load();
            store.saveConnections(List.of(new ConnectionSpec("lab", "h", 8812, "qdb", "admin", "s3cret", false)));
        }
        assertThat(Files.readString(home.resolve("connections.json"))).contains("s3cret");
        try (final Store store = new Store(home, refusing)) {
            assertThat(store.load().connections()).extracting(ConnectionSpec::password).containsExactly("s3cret");
        }
    }

    /// A connection's password goes to the secret store and not into `connections.json`, a blank one stores nothing, it
    /// reads back at the next load, and a connection saved with a blank password has its item removed.
    @Test
    void passwordsLiveInTheSecretStoreNotInTheFile() throws Exception {
        final MapSecrets secrets = new MapSecrets();
        try (final Store store = new Store(home, secrets)) {
            store.load();
            store.saveConnections(List.of(new ConnectionSpec("lab", "h", 8812, "qdb", "admin", "s3cret", false),
                    new ConnectionSpec("open", "h", 8812, "qdb", "admin", "", false)));
        }
        assertThat(Files.readString(home.resolve("connections.json"))).doesNotContain("s3cret");
        assertThat(secrets.map).containsExactly(
                Map.entry(Store.account(new ConnectionSpec("lab", "h", 8812, "qdb", "admin", "", false)), "s3cret"));
        try (final Store store = new Store(home, secrets)) {
            assertThat(store.load().connections()).extracting(ConnectionSpec::password).containsExactly("s3cret", "");
            store.saveConnections(List.of(new ConnectionSpec("open", "h", 8812, "qdb", "admin", "", false)));
        }
        assertThat(secrets.map).isEmpty();
    }

    /// When the secret store cannot be read, as with a locked keychain, the connection loads without its password and
    /// saving another change of it, or renaming it, keeps the stored item, while it names the same target.
    @Test
    void aPasswordTheStoreCouldNotReadIsNotDeletedBySaving() throws Exception {
        final MapSecrets secrets = new MapSecrets();
        try (final Store store = new Store(home, secrets)) {
            store.load();
            store.saveConnections(List.of(new ConnectionSpec("lab", "h", 8812, "qdb", "admin", "s3cret", false)));
        }
        final MapSecrets locked = new MapSecrets() {
            @Override
            public Optional<String> read(final String name) {
                throw new Secrets.Unreadable("locked");
            }
        };
        locked.map.putAll(secrets.map);
        try (final Store store = new Store(home, locked)) {
            assertThat(store.load().connections()).extracting(ConnectionSpec::password).containsExactly("");
            // saving another change of the same target, and renaming the connection away, both keep the item
            store.saveConnections(List.of(new ConnectionSpec("lab", "h", 8812, "qdb", "admin", "", true)));
            store.saveConnections(List.of(new ConnectionSpec("lab2", "h", 8812, "qdb", "admin", "", true)));
        }
        assertThat(locked.map).containsEntry(
                Store.account(new ConnectionSpec("lab", "h", 8812, "qdb", "admin", "", false)), "s3cret");
    }

    /// A connection pointed at another target while the secret store could not be read does not get the old target's
    /// password back at a later start: the item, which belonged to the old target, is deleted at the save (record 20).
    @Test
    void aRepointedConnectionDoesNotGetItsOldTargetsPasswordBackAtTheNextStart() throws Exception {
        final MapSecrets secrets = new MapSecrets();
        try (final Store store = new Store(home, secrets)) {
            store.load();
            store.saveConnections(List.of(new ConnectionSpec("lab", "h", 5432, "sales", "app", "s3cret", true,
                    "verify-full")));
        }
        final MapSecrets locked = new MapSecrets() {
            @Override
            public Optional<String> read(final String name) {
                throw new Secrets.Unreadable("locked");
            }
        };
        locked.map.putAll(secrets.map);
        try (final Store store = new Store(home, locked)) {
            assertThat(store.load().connections().getFirst().password()).isEmpty();
            // what the reducer saves after connection_save {"name":"lab","host":"elsewhere"}: no password
            store.saveConnections(List.of(new ConnectionSpec("lab", "elsewhere", 5432, "sales", "app", "", true,
                    "verify-full")));
        }
        final MapSecrets unlocked = new MapSecrets();
        unlocked.map.putAll(locked.map);
        try (final Store store = new Store(home, unlocked)) {
            final ConnectionSpec next = store.load().connections().getFirst();
            assertThat(next.host()).isEqualTo("elsewhere");
            assertThat(next.password()).as("h's password does not follow lab to elsewhere").isEmpty();
        }
    }

    /// A repoint while the secret store is locked for every call, a read and a delete alike, as a locked keychain is,
    /// does not hand the old target's password to the new one at a later start: the delete of the old item fails
    /// silently, but that item's account names its own target, so the connection pointed elsewhere never reads it
    /// (record 20).
    @Test
    void aRepointWhileTheKeychainIsLockedDoesNotHandTheOldTargetsPasswordToTheNewOne() throws Exception {
        final MapSecrets secrets = new MapSecrets();
        try (final Store store = new Store(home, secrets)) {
            store.load();
            store.saveConnections(List.of(new ConnectionSpec("lab", "h", 5432, "sales", "app", "s3cret", true,
                    "verify-full")));
        }
        final MapSecrets locked = new MapSecrets() {
            @Override
            public Optional<String> read(final String name) {
                throw new Secrets.Unreadable("locked");
            }

            @Override
            public void delete(final String name) {
                // the tool timed out on the unlock prompt; the item stays
            }
        };
        locked.map.putAll(secrets.map);
        try (final Store store = new Store(home, locked)) {
            assertThat(store.load().connections().getFirst().password()).isEmpty();
            store.saveConnections(List.of(new ConnectionSpec("lab", "elsewhere", 5432, "sales", "app", "", true,
                    "verify-full")));
        }
        assertThat(locked.map).as("the old item stays: its delete failed").containsValue("s3cret");
        final MapSecrets unlocked = new MapSecrets();
        unlocked.map.putAll(locked.map);
        try (final Store store = new Store(home, unlocked)) {
            final ConnectionSpec next = store.load().connections().getFirst();
            assertThat(next.host()).isEqualTo("elsewhere");
            assertThat(next.password()).as("h's password does not follow lab to elsewhere (record 20, amended)")
                    .isEmpty();
        }
    }

    /// An item under the connection's bare name, as comando kept passwords before an item's account named its target,
    /// names no target: it is never read for the connection, and the first save of the run deletes it.
    @Test
    void anItemUnderTheBareNameIsNeverReadAndIsDeleted() throws Exception {
        try (final Store store = new Store(home)) {
            store.load();
            store.saveConnections(List.of(new ConnectionSpec("lab", "elsewhere", 5432, "sales", "app", "", false)));
        }
        final MapSecrets secrets = new MapSecrets();
        secrets.map.put("lab", "s3cret-of-h");
        try (final Store store = new Store(home, secrets)) {
            assertThat(store.load().connections().getFirst().password()).isEmpty();
            store.saveConnections(List.of(new ConnectionSpec("lab", "elsewhere", 5432, "sales", "app", "", true)));
        }
        assertThat(secrets.map).isEmpty();
    }

    /// A connection's account names it and its target, each part encoded, so two connections never share one and a
    /// repoint changes it.
    @Test
    void aConnectionsAccountNamesItsTarget() {
        final ConnectionSpec lab = new ConnectionSpec("lab", "h", 5432, "sales", "app", "", false);
        assertThat(Store.account(lab)).isEqualTo("lab app@h:5432/sales");
        assertThat(Store.account(lab.withName("lab 2"))).isEqualTo("lab+2 app@h:5432/sales");
        assertThat(Store.account(new ConnectionSpec("a b", "h", 1, "d", "c", "", false)))
                .isNotEqualTo(Store.account(new ConnectionSpec("a", "h", 1, "d", "b c", "", false)));
        assertThat(Store.account(new ConnectionSpec("lab", "elsewhere", 5432, "sales", "app", "", false)))
                .isNotEqualTo(Store.account(lab));
    }

    /// A `connections.json` of a later version is kept, and so are the secret store's items it names: a connection of
    /// the same name the user adds meanwhile neither replaces nor deletes them (record 133).
    @Test
    void aLaterConnectionsFilesSecretsAreKeptToo() throws Exception {
        Files.writeString(home.resolve("connections.json"), """
                {"version": 2, "connections": [{"name": "prod", "host": "db.internal", "port": 5432, "database": \
                "sales", "user": "app",
                 "password": "", "prod": true, "sslMode": "verify-full", "newField": 1}]}
                """);
        Files.writeString(home.resolve("sessions.json"), "{\"version\": 1, \"sessions\": []}");
        final MapSecrets secrets = new MapSecrets();
        secrets.map.put("prod", "later-s3cret");
        try (final Store store = new Store(home, secrets)) {
            assertThat(store.load().connections()).isEmpty();
            store.saveConnections(List.of(new ConnectionSpec("prod", "localhost", 8812, "qdb", "admin", "", false)));
            store.saveConnections(List.of(new ConnectionSpec("prod", "localhost", 8812, "qdb", "admin", "other",
                    false)));
        }
        assertThat(Files.readString(home.resolve("connections.json"))).as("the file is kept")
                .contains("\"version\": 2");
        assertThat(secrets.map).as("its password is kept too").containsEntry("prod", "later-s3cret");
    }

    /// A secret store write stuck on an unanswered unlock prompt does not hold back the panels' text, which reaches its
    /// file meanwhile; the password is stored once the prompt is answered.
    @Test
    void aKeychainPromptNobodyAnswersDoesNotHoldBackPanelText() throws Exception {
        final CountDownLatch prompt = new CountDownLatch(1);
        final MapSecrets waiting = new MapSecrets() {
            @Override
            public boolean write(final String name, final String password) {
                try {
                    // the unlock prompt stays open until the test answers it
                    assertThat(prompt.await(30, TimeUnit.SECONDS)).as("the prompt was answered").isTrue();
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return super.write(name, password);
            }
        };
        try (final Store store = new Store(home, waiting)) {
            store.load();
            final PanelId id = new PanelId("p-wait");
            store.saveConnections(List.of(new ConnectionSpec("lab", "h", 8812, "qdb", "admin", "s3cret", false)));
            store.savePanels(List.of(new PanelState(id, "work", "", "")), List.of());
            store.changed(id, "SELECT 7;");
            final Path file = home.resolve("panels").resolve("work.md");
            Await.until("the panel's text on disk",
                    () -> Files.exists(file) && Files.readString(file).contains("SELECT 7;"));
            assertThat(Files.readString(file)).isEqualTo("SELECT 7;");
            prompt.countDown();
        }
        assertThat(waiting.map).containsEntry(
                Store.account(new ConnectionSpec("lab", "h", 8812, "qdb", "admin", "", false)), "s3cret");
    }

    /// The keychain's answer is decoded in both forms it prints, the quoted password and the hex form with escapes, a
    /// quoted `0x` text stays text, and an empty password is empty.
    @Test
    void keychainAnswersAreDecodedInBothForms() {
        assertThat(Secrets.Keychain.password("keychain: \"/x\"\npassword: \"pa ss\"word\"\n")).isEqualTo("pa ss\"word");
        assertThat(Secrets.Keychain.password(
                "password: 0x636F6E7472617365C3B16120E29C93  \"contrase\\303\\261a \\342\\234\\223\"\n"))
                .isEqualTo("contraseña ✓");
        assertThat(Secrets.Keychain.password("password: \"0x41\"\n")).isEqualTo("0x41");
        assertThat(Secrets.Keychain.password("password: \n")).isEmpty();
    }

    /// The login keychain stores, replaces, reads and deletes a password, with quotes and non-ASCII characters intact;
    /// it touches the real keychain, so it runs only when asked by a property.
    @Test
    void theKeychainStoresReadsAndDeletes() {
        Assumptions.assumeTrue(Boolean.getBoolean("comando.keychainTest"),
                "set -Dcomando.keychainTest=true to touch the login keychain");
        final Secrets.Keychain k = new Secrets.Keychain(Path.of("/usr/bin/security"), "comando-test");
        final String name = "test-" + System.nanoTime();
        try {
            assertThat(k.write(name, "pa ss\"word")).isTrue();
            assertThat(k.read(name)).contains("pa ss\"word");
            assertThat(k.write(name, "second")).isTrue();
            assertThat(k.read(name)).contains("second");
            assertThat(k.write(name, "contraseña ✓")).isTrue();
            assertThat(k.read(name)).contains("contraseña ✓");
        } finally {
            k.delete(name);
        }
        assertThat(k.read(name)).isEmpty();
    }

    /// A folder naming an index file that is missing inside the config folder gets it created once, with a heading and
    /// a note on how it is kept; an existing index, a path into a missing subfolder and a folder outside the config
    /// folder are left alone.
    @Test
    void anIndexNamedButMissingInsideTheConfigFolderIsCreatedOnceAndNothingElseIs() throws Exception {
        final Path claude = Files.createDirectories(home.resolve(".claude"));
        final Path skills = Files.createDirectories(claude.resolve("skills"));
        final Path memory = Files.createDirectories(claude.resolve("MEMORY"));
        Files.writeString(memory.resolve("MEMORY.md"), "kept\n");
        final Path repo = Files.createDirectories(home.resolve("repo"));
        final List<FolderRoot> folders = List.of(
                new FolderRoot("Skills", skills.toString(), "INDEX.md", List.of()),
                new FolderRoot("Memory", memory.toString(), "MEMORY.md", List.of()),
                new FolderRoot("Deep", skills.toString(), "gone/INDEX.md", List.of()),
                new FolderRoot("Outside", repo.toString(), "INDEX.md", List.of()));

        assertThat(Store.createIndexes(folders, claude)).containsExactly(skills.resolve("INDEX.md"));
        assertThat(Files.readString(skills.resolve("INDEX.md"))).startsWith("# Skills\n")
                .contains("`/reflect` keeps it current");
        assertThat(Files.readString(memory.resolve("MEMORY.md"))).as("an index that exists is left")
                .isEqualTo("kept\n");
        assertThat(skills.resolve("gone")).as("no folder is made for it").doesNotExist();
        assertThat(repo.resolve("INDEX.md")).as("outside Claude Code's folder").doesNotExist();
        assertThat(Store.createIndexes(folders, claude)).as("once").isEmpty();
    }

    /// A folder of the brain, which may lie outside the kit's folder (D10), gets its missing index too; a folder in
    /// neither root is left alone.
    @Test
    void anIndexMissingInAFolderOfTheBrainIsCreated() throws Exception {
        final Path kit = Files.createDirectories(home.resolve("comando-kit"));
        final Path memory = Files.createDirectories(home.resolve("comando-brain/MEMORY"));
        final Path repo = Files.createDirectories(home.resolve("repo"));
        final List<FolderRoot> folders = List.of(new FolderRoot("Memory", memory.toString(), "MEMORY.md", List.of()),
                new FolderRoot("Outside", repo.toString(), "INDEX.md", List.of()));
        assertThat(Store.createIndexes(folders, List.of(kit, home.resolve("comando-brain"))))
                .containsExactly(memory.resolve("MEMORY.md"));
        assertThat(repo.resolve("INDEX.md")).doesNotExist();
    }

    /// Without a kit, saving the folders creates no index file: the default folder, the user's own `~/.claude`, never
    /// gains a `CLAUDE.md`, which every Claude Code session of theirs would load (D10). With a kit, the kit's folder
    /// and its brain are where a missing index is created.
    @Test
    void withoutAKitSavingTheFoldersCreatesNoIndexInTheUsersOwnClaudeFolder() throws Exception {
        final Path claude = Files.createDirectories(home.resolve(".claude"));
        final KitRoot outer = KitRoot.current();
        KitRoot.use(KitRoot.plain(claude));
        try (final Store store = new Store(home.resolve("data"))) {
            store.saveFolders(FolderRoot.defaults(claude));
            store.saveNow().get(5, TimeUnit.SECONDS);
        } finally {
            KitRoot.use(outer);
        }
        assertThat(claude.resolve("CLAUDE.md")).as("the user's own Claude Code folder").doesNotExist();
        assertThat(Store.indexRoots(KitRoot.plain(claude))).as("no kit").isEmpty();

        final Path kit = home.resolve("comando-kit");
        final Path brain = home.resolve("comando-brain");
        final KitRoot withKit = new KitRoot(kit,
                Optional.of(new KitRoot.Manifest("k", brain.toString(), List.of(), List.of(), List.of(), List.of())),
                claude);
        assertThat(Store.indexRoots(withKit)).as("a kit and its brain").containsExactly(kit, brain);
    }

    /// The kit's `Memory` folder lies in the brain (`root: brain`). The first start runs on brain A; the next one, with
    /// `COMANDO_BRAIN` naming brain B, finds the Brain tab's Memory moved to B with the brain, as D10 says a brain
    /// moved by `COMANDO_BRAIN` takes its folders with it, at every start and not only the first on the kit.
    @Test
    void aBrainMovedByComandoBrainTakesItsFilesTabFoldersWithIt() throws Exception {
        final Path kit = Files.createDirectories(home.resolve("comando-kit"));
        final Path a = Files.createDirectories(home.resolve("brain-a/MEMORY")).getParent();
        final Path b = Files.createDirectories(home.resolve("brain-b/MEMORY")).getParent();
        Files.writeString(kit.resolve(KitRoot.FILE), """
                {"kit": 1, "name": "k", "brain": "%s",
                 "folders": [{"name": "Memory", "root": "brain", "path": "MEMORY", "index": "MEMORY.md", "icon": \
                "memory", "group": "Brain"}]}
                """.formatted(a));
        final KitRoot.Manifest manifest = KitJson.read(kit.resolve(KitRoot.FILE));
        final Path user = home.resolve(".claude");
        final Path data = Files.createDirectories(home.resolve("data"));
        final KitRoot first = new KitRoot(kit, Optional.of(manifest), user, "", "");
        try (final Store store = new Store(data)) {
            assertThat(store.withKitFolders(store.loadFolders(kit), first)).extracting(FolderRoot::path)
                    .as("first start, brain A")
                    .containsExactly(a.resolve("MEMORY").toString());
        }
        final KitRoot moved = new KitRoot(kit, Optional.of(manifest), user, "", b.toString());
        try (final Store store = new Store(data)) {
            assertThat(store.withKitFolders(store.loadFolders(kit), moved)).extracting(FolderRoot::path)
                    .as("next start, COMANDO_BRAIN names B")
                    .containsExactly(b.resolve("MEMORY").toString());
        }
        try (final Store store = new Store(data)) {
            assertThat(store.loadFolders(kit)).extracting(FolderRoot::path).as("saved")
                    .containsExactly(b.resolve("MEMORY").toString());
        }
    }

    /// A folders file that cannot be read at a start is not saved over, and the kit's folders are not recorded as
    /// shown: the next start, with the file readable, adds them to the user's list.
    @Test
    void aFoldersFileUnreadableAtTheFirstStartGetsTheKitsFoldersAtTheNext() throws Exception {
        final Path kit = Files.createDirectories(home.resolve("comando-kit"));
        final Path brain = Files.createDirectories(home.resolve("brain/MEMORY")).getParent();
        final KitRoot.Manifest manifest = new KitRoot.Manifest("k", brain.toString(),
                List.of(new FolderRoot("Memory", "MEMORY", "", List.of(), "memory")),
                List.of(), List.of(), List.of(), List.of(), Set.of("Memory"));
        final KitRoot root = new KitRoot(kit, Optional.of(manifest), home.resolve(".claude"), "", "");
        final Path data = Files.createDirectories(home.resolve("data"));
        final Path notes = Files.createDirectories(home.resolve("notes"));
        try (final Store store = new Store(data)) {
            store.saveFolders(List.of(new FolderRoot("Notes", notes.toString(), "", List.of())));
        }
        final Path file = data.resolve("folders.json");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"));
        try (final Store store = new Store(data)) {
            store.withKitFolders(store.loadFolders(kit), root);
        } finally {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        }
        try (final Store store = new Store(data)) {
            assertThat(store.withKitFolders(store.loadFolders(kit), root)).extracting(FolderRoot::path)
                    .as("the user's folder kept, the kit's added")
                    .contains(notes.toString(), brain.resolve("MEMORY").toString());
        }
    }

    /// A kit folder the user pointed elsewhere stays where the user put it when the brain moves, and so does the user's
    /// own folder; a folder of the kit's own root follows the kit to another root.
    @Test
    void aKitFolderTheUserPointedElsewhereStaysWhenTheBrainMovesAndTheKitsFoldersFollowTheKit() throws Exception {
        final Path kit = Files.createDirectories(home.resolve("comando-kit"));
        final Path other = Files.createDirectories(home.resolve("kit-two"));
        final Path a = Files.createDirectories(home.resolve("brain-a/MEMORY")).getParent();
        final Path b = Files.createDirectories(home.resolve("brain-b/MEMORY")).getParent();
        final Path notes = Files.createDirectories(home.resolve("notes"));
        final KitRoot.Manifest manifest = new KitRoot.Manifest("k", a.toString(),
                List.of(new FolderRoot("Memory", "MEMORY", "", List.of(), "memory"),
                        new FolderRoot("Skills", "skills", "", List.of())),
                List.of(), List.of(), List.of(), List.of(), Set.of("Memory"));
        final Path user = home.resolve(".claude");
        final Path data = Files.createDirectories(home.resolve("data"));
        final FolderRoot own = new FolderRoot("Notes", notes.toString(), "", List.of());
        try (final Store store = new Store(data)) {
            final List<FolderRoot> first = store.withKitFolders(store.loadFolders(kit),
                    new KitRoot(kit, Optional.of(manifest), user, "", ""));
            final List<FolderRoot> edited = new ArrayList<>(first);
            edited.set(0, new FolderRoot("Memory", notes.resolve("memory").toString(), "", List.of(), "memory"));
            edited.add(own);
            store.saveFolders(edited);
        }
        try (final Store store = new Store(data)) {
            assertThat(store.withKitFolders(store.loadFolders(kit),
                    new KitRoot(kit, Optional.of(manifest), user, "", b.toString())))
                    .extracting(FolderRoot::path)
                    .as("the brain moved: the user's Memory and Notes stay, Skills is the kit's")
                    .containsExactly(notes.resolve("memory").toString(), kit.resolve("skills").toString(),
                            notes.toString());
        }
        try (final Store store = new Store(data)) {
            assertThat(store.withKitFolders(store.loadFolders(other),
                    new KitRoot(other, Optional.of(manifest), user, "", b.toString())))
                    .extracting(FolderRoot::path).as("another kit: its Skills replaces the first kit's")
                    .containsExactly(notes.resolve("memory").toString(), other.resolve("skills").toString(),
                            notes.toString());
        }
    }

    /** A secret store in memory. */
    static class MapSecrets implements Secrets {
        final Map<String, String> map = new ConcurrentHashMap<>();

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public Optional<String> read(final String name) {
            return Optional.ofNullable(map.get(name));
        }

        @Override
        public boolean write(final String name, final String password) {
            map.put(name, password);
            return true;
        }

        @Override
        public void delete(final String name) {
            map.remove(name);
        }
    }
}
