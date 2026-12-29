package dev.marregui.comando.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.testkit.Await;
import dev.marregui.comando.ui.PanelTexts;

import static org.assertj.core.api.Assertions.assertThat;

/// A panel's text lives in a Markdown file of its own, kept in step with the editor and with outside edits.
class PanelFilesTest {

    @TempDir
    Path home;

    /// Each panel's text is saved as a Markdown file in the panels folder named after its title, `panels.json` names
    /// the file and holds no text, and a fresh start reads titles, text and file paths back.
    @Test
    void eachPanelsTextIsAMarkdownFileNamedAfterItsTitleAndPanelsJsonHoldsNoText() throws Exception {
        final PanelId spec = new PanelId("a");
        final PanelId notes = new PanelId("b");
        try (final Store store = new Store(home)) {
            store.load();
            store.savePanels(List.of(new PanelState(spec, "lane spec", "", ""), new PanelState(notes, "notes", "", "")),
                    List.of());
            store.changed(spec, "# Lane\n\nSELECT 1;\n");
            store.changed(notes, "todo");
            assertThat(store.saveNow().get(5, TimeUnit.SECONDS)).isNull();
            assertThat(store.document(spec)).as("a panel's own file, not a document opened in it").isFalse();
        }
        assertThat(Files.readString(dir().resolve("lane spec.md"))).isEqualTo("# Lane\n\nSELECT 1;\n");
        assertThat(Files.readString(dir().resolve("notes.md"))).isEqualTo("todo");
        final String json = Files.readString(home.resolve("panels.json"));
        assertThat(json).contains("\"file\" : \"lane spec.md\"").doesNotContain("content").doesNotContain("SELECT 1");
        try (final Store store = new Store(home)) {
            final Store.Loaded loaded = store.load();
            assertThat(loaded.panels()).extracting(PanelState::title).containsExactly("lane spec", "notes");
            assertThat(store.load(spec)).isEqualTo("# Lane\n\nSELECT 1;\n");
            assertThat(store.file(spec)).contains(dir().resolve("lane spec.md"));
        }
    }

    /// Text that an older comando kept inside `panels.json` moves into the panel's own file at the first load, and
    /// `panels.json` is rewritten without it.
    @Test
    void textStoredInPanelsJsonBeforePanelsHadFilesMovesIntoFiles() throws Exception {
        Files.writeString(home.resolve("connections.json"), "[]");
        Files.writeString(home.resolve("sessions.json"), "[]");
        Files.writeString(home.resolve("panels.json"), """
                [{"id":"p","title":"main","connection":"","session":"","content":"SELECT 42;"}]""");
        try (final Store store = new Store(home)) {
            store.load();
            assertThat(store.load(new PanelId("p"))).isEqualTo("SELECT 42;");
        }
        assertThat(Files.readString(dir().resolve("main.md"))).isEqualTo("SELECT 42;");
        assertThat(Files.readString(home.resolve("panels.json"))).contains("\"file\" : \"main.md\"")
                .doesNotContain("content");
    }

    /// Titles equal but for case get numbered file names, and renaming a panel moves its file to the name its new title
    /// makes safe, with its text.
    @Test
    void aRenamedPanelMovesItsFileAndEqualTitlesGetNumberedNames() throws Exception {
        final PanelId one = new PanelId("1");
        final PanelId two = new PanelId("2");
        try (final Store store = new Store(home)) {
            store.load();
            store.savePanels(List.of(new PanelState(one, "Draft", "", ""), new PanelState(two, "draft", "", "")),
                    List.of());
            store.changed(one, "first");
            store.changed(two, "second");
            store.saveNow().get(5, TimeUnit.SECONDS);
            // case-insensitive, as APFS is by default
            assertThat(names()).containsExactly("Draft.md", "draft 2.md");

            store.savePanels(List.of(new PanelState(one, "spec: a/b", "", ""), new PanelState(two, "draft", "", "")),
                    List.of());
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(names()).containsExactly("draft 2.md", "spec- a-b.md");
            assertThat(Files.readString(dir().resolve("spec- a-b.md"))).isEqualTo("first");
        }
    }

    /// A new panel whose title matches a file left by an earlier panel takes the next numbered name and leaves that
    /// file's text alone.
    @Test
    void aNewPanelNeverTakesTheFileOfAClosedOne() throws Exception {
        Files.createDirectories(dir());
        Files.writeString(dir().resolve("spec.md"), "kept from an earlier panel");
        final PanelId id = new PanelId("n");
        try (final Store store = new Store(home)) {
            store.load();
            store.savePanels(List.of(new PanelState(id, "spec", "", "")), List.of());
            store.changed(id, "new");
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(Files.readString(dir().resolve("spec.md"))).isEqualTo("kept from an earlier panel");
        assertThat(Files.readString(dir().resolve("spec 2.md"))).isEqualTo("new");
    }

    /// When a panel's file was changed by another editor since comando last wrote it, comando's next save overwrites it
    /// but first keeps the outside version in a file named `(outside comando ...)` and posts one notice.
    @Test
    void anEditMadeOutsideComandoIsKeptAsideAndTheUserIsTold() throws Exception {
        final PanelId id = new PanelId("x");
        final List<String> notices = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onNotice(notices::add);
            store.load();
            store.savePanels(List.of(new PanelState(id, "spec", "", "")), List.of());
            store.changed(id, "comando's text");
            store.saveNow().get(5, TimeUnit.SECONDS);
            final Path f = dir().resolve("spec.md");
            Files.writeString(f, "edited in the IDE");
            Files.setLastModifiedTime(f, FileTime.fromMillis(Files.getLastModifiedTime(f).toMillis() + 2_000));

            store.changed(id, "comando's next text");
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(Files.readString(dir().resolve("spec.md"))).isEqualTo("comando's next text");
        assertThat(names()).hasSize(2).anyMatch(n -> n.startsWith("spec (outside comando ") && n.endsWith(".md"));
        final Path aside = dir()
                .resolve(names().stream().filter(n -> n.startsWith("spec (outside")).findFirst().orElseThrow());
        assertThat(Files.readString(aside)).isEqualTo("edited in the IDE");
        assertThat(notices).singleElement().asString().startsWith("spec.md changed outside comando");
    }

    /// The time in the name of a version kept aside is UTC, whatever zone the machine is in: here one 14 hours ahead.
    @Test
    void theNameOfAVersionKeptAsideHoldsTheTimeInUtc() throws Exception {
        final PanelId id = new PanelId("z");
        final TimeZone zone = TimeZone.getDefault();
        final LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"));
        try (final Store store = new Store(home)) {
            store.load();
            store.savePanels(List.of(new PanelState(id, "spec", "", "")), List.of());
            store.changed(id, "comando's text");
            assertThat(store.saveNow().get(5, TimeUnit.SECONDS)).isNull();
            writeOutside(dir().resolve("spec.md"), "outside");
            store.changed(id, "comando's next text");
            assertThat(store.saveNow().get(5, TimeUnit.SECONDS)).isNull();
        } finally {
            TimeZone.setDefault(zone);
        }
        final String prefix = "spec (outside comando ";
        final String aside = names().stream().filter(n -> n.startsWith(prefix)).findFirst().orElseThrow();
        final LocalDateTime named = LocalDateTime.parse(aside.substring(prefix.length(), aside.indexOf(')')),
                DateTimeFormatter.ofPattern("yyyy-MM-dd HHmmss"));
        assertThat(named).isBetween(before, LocalDateTime.now(ZoneOffset.UTC));
    }

    /// A closed panel keeps its file with the text it had when it closed, blank or not, nothing is deleted on close,
    /// and after a restart it is listed among the closed panels with that text.
    @Test
    void aClosedPanelKeepsItsFileWithItsLastTextBlankOrNotAndComesBackClosed() throws Exception {
        final PanelId full = new PanelId("f");
        final PanelId blank = new PanelId("b");
        try (final Store store = new Store(home)) {
            store.load();
            store.savePanels(List.of(new PanelState(full, "full", "", ""), new PanelState(blank, "blank", "", "")),
                    List.of());
            store.changed(full, "saved");
            store.changed(blank, "x");
            store.saveNow().get(5, TimeUnit.SECONDS);

            store.changed(full, "typed just before closing");
            store.changed(blank, "  \n");
            // the reducer's order on close: forget, then the lists with the panel among the closed ones
            store.forget(full);
            store.forget(blank);
            store.savePanels(List.of(),
                    List.of(new PanelState(full, "full", "", ""), new PanelState(blank, "blank", "", "")));
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(store.file(full)).as("known after closing, for reopening").contains(dir().resolve("full.md"));
            assertThat(store.load(full)).as("kept in memory while closed").isEqualTo("typed just before closing");
        }
        assertThat(names()).as("nothing is deleted on close").containsExactly("blank.md", "full.md");
        assertThat(Files.readString(dir().resolve("full.md"))).isEqualTo("typed just before closing");
        try (final Store store = new Store(home)) {
            final Store.Loaded loaded = store.load();
            assertThat(loaded.closed()).extracting(PanelState::title).containsExactly("full", "blank");
            assertThat(store.load(full)).isEqualTo("typed just before closing");
        }
        assertThat(Files.readString(home.resolve("panels.json"))).contains("\"closed\" : true");
    }

    /// A Markdown file in the panels folder that no panel names is listed as a closed panel under the sessions, with a
    /// notice and its text; half-written temporary files are ignored.
    @Test
    void aFileOfThePanelsFolderWithoutAPanelBecomesAClosedPanel() throws Exception {
        Files.createDirectories(dir());
        Files.writeString(dir().resolve("main.md"), "mine");
        Files.writeString(dir().resolve("reviews.md"), "left by a closed panel");
        Files.writeString(dir().resolve(".main.md123.tmp"), "half written");
        Files.writeString(home.resolve("connections.json"), "[]");
        Files.writeString(home.resolve("sessions.json"), "[]");
        Files.writeString(home.resolve("panels.json"), """
                [{"id":"m","title":"main","connection":"","session":"","file":"main.md"}]""");
        final List<String> notices = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onNotice(notices::add);
            final Store.Loaded loaded = store.load();
            assertThat(loaded.panels()).extracting(PanelState::title).containsExactly("main");
            assertThat(loaded.closed()).singleElement().satisfies(p -> {
                assertThat(p.title()).isEqualTo("reviews");
                assertThat(store.load(p.id())).isEqualTo("left by a closed panel");
            });
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(notices)
                .containsExactly("reviews.md has no panel; listed as closed under the sessions, without a session");
        assertThat(Files.readString(home.resolve("panels.json"))).contains("\"file\" : \"reviews.md\"")
                .contains("\"closed\" : true");
    }

    /// A stored file name that differs only in case from the file on disk still finds its file, so every file of the
    /// panels folder belongs to a panel and the typed text is reachable.
    @Test
    void everyFileOfThePanelsFolderBelongsToAPanelWhenAStoredNameDiffersInCase() throws Exception {
        Files.createDirectories(dir());
        Files.writeString(dir().resolve("SPEC.md"), "typed");
        Files.writeString(home.resolve("connections.json"), "[]");
        Files.writeString(home.resolve("sessions.json"), "[]");
        Files.writeString(home.resolve("panels.json"), """
                [{"id":"s","title":"spec","connection":"","session":"","file":"spec.md"}]""");
        try (final Store store = new Store(home)) {
            final Store.Loaded loaded = store.load();
            store.saveNow().get(5, TimeUnit.SECONDS);
            final List<PanelState> all = new ArrayList<>(loaded.panels());
            all.addAll(loaded.closed());
            for (final String name : names()) {
                final Path f = dir().resolve(name);
                assertThat(all).as(name + " has a panel")
                        .anyMatch(p -> store.file(p.id()).map(x -> same(x, f)).orElse(false));
            }
            assertThat(all).as("the typed text is reachable").anyMatch(p -> store.load(p.id()).equals("typed"));
        }
    }

    /// A panels folder with no JSON files at all, as after losing the data root's settings, is adopted file by file as
    /// closed panels.
    @Test
    void aPanelsFolderWithoutTheJsonFilesIsAdoptedAsClosedPanels() throws Exception {
        Files.createDirectories(dir());
        Files.writeString(dir().resolve("notes.md"), "kept");
        try (final Store store = new Store(home)) {
            final Store.Loaded loaded = store.load();
            assertThat(loaded.closed()).extracting(PanelState::title).containsExactly("notes");
        }
    }

    /// A document opened from elsewhere whose folder refuses the last write at close keeps its text and comes back
    /// after a restart on its own path, never as a copy in the panels folder.
    @Test
    void aDocumentWhoseLastWriteFailsAtCloseComesBackOnItsOwnPathNeverAsAPanelFile() throws Exception {
        final Path docs = Files.createDirectories(home.resolve("docs"));
        final Path doc = Files.writeString(docs.resolve("PLAN.md"), "# plan");
        final PanelId id = new PanelId("d");
        final PanelState own = new PanelState(new PanelId("o"), "spec", "", "");
        final Set<PosixFilePermission> writable = Files.getPosixFilePermissions(docs);
        try {
            try (final Store store = new Store(home)) {
                store.load();
                assertThat(store.open(id, doc).get(5, TimeUnit.SECONDS)).isEqualTo(PanelTexts.Opened.BOUND);
                store.savePanels(List.of(own, new PanelState(id, "PLAN", "", "", true)), List.of());
                store.saveNow().get(5, TimeUnit.SECONDS);
                Files.setPosixFilePermissions(docs, PosixFilePermissions.fromString("r-xr-xr-x"));
                store.changed(id, "typed, then closed while docs/ refuses writes");
                store.forget(id);
                store.savePanels(List.of(own), List.of());
                store.saveNow().get(5, TimeUnit.SECONDS);
            }
        } finally {
            Files.setPosixFilePermissions(docs, writable);
        }
        try (final Store store = new Store(home)) {
            final Store.Loaded loaded = store.load();
            store.saveNow().get(5, TimeUnit.SECONDS);
            final PanelState back = loaded.panels().stream().filter(p -> p.id().equals(id)).findFirst().orElseThrow();
            assertThat(back.document()).isTrue();
            assertThat(store.file(id)).contains(doc);
            assertThat(store.load(id)).isEqualTo("typed, then closed while docs/ refuses writes");
        }
        assertThat(dir().resolve("PLAN.md")).as("never a copy in panels/").doesNotExist();
    }

    /// A document that cannot be read at the start keeps its path in `panels.json` and is not copied into the panels
    /// folder.
    @Test
    void aDocumentUnreadableAtTheStartKeepsItsPathAndNeverBecomesAPanelFile() throws Exception {
        final Path docs = Files.createDirectories(home.resolve("docs"));
        final Path doc = Files.writeString(docs.resolve("PLAN.md"), "# plan");
        Files.writeString(home.resolve("connections.json"), "[]");
        Files.writeString(home.resolve("sessions.json"), "[]");
        Files.writeString(home.resolve("panels.json"), """
                [{"id":"d","title":"PLAN","connection":"","session":"","file":"%s","content":"typed, never \
                written"}]""".formatted(doc));
        final Set<PosixFilePermission> readable = Files.getPosixFilePermissions(doc);
        Files.setPosixFilePermissions(doc, PosixFilePermissions.fromString("---------"));
        try (final Store store = new Store(home)) {
            store.load();
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(store.file(new PanelId("d"))).contains(doc);
        } finally {
            Files.setPosixFilePermissions(doc, readable);
        }
        assertThat(dir().resolve("PLAN.md")).as("never a copy in panels/").doesNotExist();
        assertThat(Files.readString(home.resolve("panels.json"))).contains(doc.toString());
    }

    /// A log opened as a document is reported each time it grows, once per version, and never written by comando.
    @Test
    void aGrowingLogIsReportedAsItGrows() throws Exception {
        final Path logs = Files.createDirectories(home.resolve("logs"));
        final Path log = Files.writeString(logs.resolve("x.log"), "one\n");
        Files.writeString(home.resolve("connections.json"), "[]");
        Files.writeString(home.resolve("sessions.json"), "[]");
        Files.writeString(home.resolve("panels.json"), """
                [{"id":"l","title":"x.log","connection":"","session":"","file":"%s"}]""".formatted(log));
        final List<PanelTexts.Outside> outside = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onOutsideChange(outside::add);
            store.load();
            assertThat(store.load(new PanelId("l"))).isEqualTo("one\n");
            writeOutside(log, "one\ntwo\n");
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            assertThat(outside).extracting(PanelTexts.Outside::text).containsExactly("one\ntwo\n");
            assertThat(outside.getFirst().take().getAsBoolean()).isTrue();
            writeOutside(log, "one\ntwo\nthree\n");
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            assertThat(outside).extracting(PanelTexts.Outside::text).containsExactly("one\ntwo\n", "one\ntwo\nthree\n");
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(log).hasContent("one\ntwo\nthree\n");
    }

    /// Text typed after an outside change was reported, with the autosave landing before the window answers, wins: the
    /// report's `take` declines and the typed text stays the panel's text.
    @Test
    void anEditAfterAnOutsideChangeReportIsNotReplacedEvenOnceItIsSaved() throws Exception {
        final PanelId id = new PanelId("w");
        final List<PanelTexts.Outside> outside = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onOutsideChange(outside::add);
            store.load();
            store.savePanels(List.of(new PanelState(id, "spec", "", "")), List.of());
            store.changed(id, "v1");
            store.saveNow().get(5, TimeUnit.SECONDS);
            writeOutside(dir().resolve("spec.md"), "from the IDE");
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            // the user types and the autosave lands before the report reaches the EDT
            store.changed(id, "typed after the report");
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(outside.getFirst().take().getAsBoolean()).as("the typing wins").isFalse();
            assertThat(store.load(id)).isEqualTo("typed after the report");
        }
    }

    /// Text typed after a deletion was reported, with the autosave landing before the window answers, keeps the panel:
    /// the report's `remove` declines and the save writes the file again.
    @Test
    void anEditAfterADeletionReportKeepsThePanelEvenOnceItIsSaved() throws Exception {
        final PanelId id = new PanelId("e");
        final List<PanelTexts.Deleted> deleted = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onDeleted(deleted::add);
            store.load();
            store.savePanels(List.of(new PanelState(id, "spec", "", "")), List.of());
            store.changed(id, "v1");
            store.saveNow().get(5, TimeUnit.SECONDS);
            Files.delete(dir().resolve("spec.md"));
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            // the user types and the autosave lands before the report reaches the EDT
            store.changed(id, "typed after the report");
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(deleted).singleElement().matches(d -> !d.remove().getAsBoolean(), "the panel stays");
        }
        assertThat(Files.readString(dir().resolve("spec.md"))).isEqualTo("typed after the report");
    }

    /// A new panel gets its file at the first save even when empty, and a removed panel loses it, a save running before
    /// the list without the panel arrives not bringing it back.
    @Test
    void aNewPanelGetsItsFileAtOnceEvenEmptyAndARemovedOneLosesIt() throws Exception {
        final PanelId id = new PanelId("e");
        try (final Store store = new Store(home)) {
            store.load();
            store.savePanels(List.of(new PanelState(id, "empty", "", "")), List.of());
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(Files.readString(dir().resolve("empty.md"))).isEmpty();

            store.delete(id);
            // a save that runs before the list without the panel arrives does not bring the file back
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(dir().resolve("empty.md")).doesNotExist();
            store.savePanels(List.of(), List.of());
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(dir().resolve("empty.md")).doesNotExist();
        assertThat(Files.readString(home.resolve("panels.json"))).doesNotContain("empty");
    }

    /// A stored file name that reaches out of the panels folder is read as a document, and removing its panel leaves
    /// the file in place.
    @Test
    void aStoredNameReachingOutOfTheFolderIsADocumentAndIsNeverDeleted() throws Exception {
        final Path outside = Files.writeString(home.resolve("victim.md"), "keep");
        final PanelFiles files = new PanelFiles(dir(), _ -> { });
        assertThat(files.read("x", "victim", "../victim.md")).isEqualTo("keep");
        assertThat(files.document("x")).isTrue();
        files.remove("x");
        assertThat(Files.readString(outside)).isEqualTo("keep");
    }

    /// Deleting the panel of a bound document leaves the document on disk with its text.
    @Test
    void removingADocumentsPanelNeverDeletesTheDocument() throws Exception {
        final Path doc = Files.writeString(home.resolve("PLAN.md"), "# plan");
        final PanelId id = new PanelId("d");
        try (final Store store = new Store(home)) {
            store.load();
            assertThat(store.open(id, doc).get(5, TimeUnit.SECONDS)).isEqualTo(PanelTexts.Opened.BOUND);
            store.savePanels(List.of(new PanelState(id, "PLAN", "", "", true)), List.of());
            store.saveNow().get(5, TimeUnit.SECONDS);
            store.delete(id);
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(Files.readString(doc)).isEqualTo("# plan");
    }

    /// At the start, a closed panel whose file was deleted while comando was closed is dropped with a notice, and an
    /// open panel whose file is missing gets an empty one.
    @Test
    void atTheStartAClosedPanelWhoseFileIsGoneIsDroppedAndAnOpenOneGetsAnEmptyFile() throws Exception {
        Files.writeString(home.resolve("connections.json"), "[]");
        Files.writeString(home.resolve("sessions.json"), "[]");
        Files.writeString(home.resolve("panels.json"), """
                [{"id":"o","title":"open","connection":"","session":"","file":"open.md"},
                 {"id":"c","title":"closed","connection":"","session":"","file":"closed.md","closed":true}]""");
        final List<String> notices = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onNotice(notices::add);
            final Store.Loaded loaded = store.load();
            assertThat(loaded.panels()).extracting(PanelState::title).containsExactly("open");
            assertThat(loaded.closed()).isEmpty();
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(notices).containsExactly("closed.md was deleted while comando was closed; its panel is gone");
        assertThat(Files.readString(dir().resolve("open.md"))).as("a blank panel of an older comando gets its file")
                .isEmpty();
    }

    /// Opening a file from the panels folder binds it under its own name and saves into it, while a file that no longer
    /// exists is refused with its name in the reason.
    @Test
    void aSpecOpensFromTheFolderOnlyAndKeepsItsName() throws Exception {
        final Path elsewhere = Files.writeString(home.resolve("other.md"), "no");
        final PanelId id = new PanelId("o");
        try (final Store store = new Store(home)) {
            store.load();
            // put in the folder while comando runs: loose until the next start, so ⌘O binds it
            Files.writeString(Files.createDirectories(dir()).resolve("Release plan.md"), "# Release");
            assertThat(store.open(new PanelId("g"), dir().resolve("gone.md")).get(5, TimeUnit.SECONDS))
                    .isEqualTo(PanelTexts.Opened.refused("gone.md no longer exists"));
            assertThat(store.open(id, dir().resolve("Release plan.md")).get(5, TimeUnit.SECONDS))
                    .isEqualTo(PanelTexts.Opened.BOUND);
            assertThat(store.load(id)).isEqualTo("# Release");
            store.savePanels(List.of(new PanelState(id, PanelFiles.title(dir().resolve("Release plan.md")), "", "")),
                    List.of());
            store.changed(id, "# Release\n\nmore");
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(names()).containsExactly("Release plan.md");
        assertThat(Files.readString(dir().resolve("Release plan.md"))).isEqualTo("# Release\n\nmore");
    }

    /// An outside edit is reported once, never for comando's own writes, and taking it makes the outside version the
    /// panel's text, with no copy kept aside.
    @Test
    void anOutsideEditIsReportedOnceAndTakingItMakesItThePanelsText() throws Exception {
        final PanelId id = new PanelId("w");
        final List<PanelTexts.Outside> outside = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onOutsideChange(outside::add);
            store.load();
            store.savePanels(List.of(new PanelState(id, "spec", "", "")), List.of());
            store.changed(id, "v1");
            store.saveNow().get(5, TimeUnit.SECONDS);
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            assertThat(outside).as("comando's own write is no outside change").isEmpty();

            writeOutside(dir().resolve("spec.md"), "v2 from Claude's Edit tool");
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            assertThat(outside).singleElement().satisfies(o -> {
                assertThat(o.panel()).isEqualTo(id);
                assertThat(o.file()).isEqualTo("spec.md");
                assertThat(o.text()).isEqualTo("v2 from Claude's Edit tool");
            });
            assertThat(outside.getFirst().take().getAsBoolean()).isTrue();
            assertThat(store.load(id)).isEqualTo("v2 from Claude's Edit tool");

            store.changed(id, "v3");
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(names()).as("a taken outside version is not kept aside").containsExactly("spec.md");
        assertThat(Files.readString(dir().resolve("spec.md"))).isEqualTo("v3");
    }

    /// A look at the panels' files asked for now has, once it completes, reported an open panel's outside change and
    /// given a closed panel its file's new text: what the window runs after it finds both.
    @Test
    void aLookAskedForNowHasReportedTheChangesWhenItCompletes() throws Exception {
        final PanelId open = new PanelId("o");
        final PanelId shut = new PanelId("s");
        final List<PanelTexts.Outside> outside = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onOutsideChange(outside::add);
            store.load();
            store.savePanels(List.of(new PanelState(open, "spec", "", "")),
                    List.of(new PanelState(shut, "old", "", "")));
            store.changed(open, "v1");
            store.changed(shut, "closed v1");
            store.saveNow().get(5, TimeUnit.SECONDS);

            writeOutside(dir().resolve("spec.md"), "regenerated");
            writeOutside(dir().resolve("old.md"), "closed, regenerated");
            store.checkNow().get(5, TimeUnit.SECONDS);
            assertThat(outside).extracting(PanelTexts.Outside::text).containsExactly("regenerated");
            assertThat(store.load(shut)).isEqualTo("closed, regenerated");
        }
    }

    /// An outside edit meeting text typed since the report is not taken, and the next save keeps the outside version
    /// aside under an `(outside comando ...)` name.
    @Test
    void anOutsideEditMeetingUnsavedEditsIsNotTakenAndIsKeptAside() throws Exception {
        final PanelId id = new PanelId("u");
        final List<PanelTexts.Outside> outside = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onOutsideChange(outside::add);
            store.load();
            store.savePanels(List.of(new PanelState(id, "spec", "", "")), List.of());
            store.changed(id, "v1");
            store.saveNow().get(5, TimeUnit.SECONDS);

            writeOutside(dir().resolve("spec.md"), "outside");
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            store.changed(id, "typed after the report");
            assertThat(outside.getFirst().take().getAsBoolean()).as("the typing wins").isFalse();
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(Files.readString(dir().resolve("spec.md"))).isEqualTo("typed after the report");
        assertThat(names()).hasSize(2).anyMatch(n -> n.startsWith("spec (outside comando "));
    }

    /// A deleted panel file, open or closed, is reported once and its panel goes unless text was typed since, the
    /// removed panel's file not being written again and a kept one being written back on the next save.
    @Test
    void aPanelsFileDeletedOutsideIsReportedForThePanelToBeRemovedUnlessEditedSince() throws Exception {
        final PanelId open = new PanelId("d");
        final PanelId shut = new PanelId("s");
        final List<PanelTexts.Deleted> deleted = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onDeleted(deleted::add);
            store.load();
            store.savePanels(List.of(new PanelState(open, "spec", "", "")),
                    List.of(new PanelState(shut, "old", "", "")));
            store.changed(open, "kept");
            store.changed(shut, "old text");
            store.saveNow().get(5, TimeUnit.SECONDS);

            Files.delete(dir().resolve("spec.md"));
            Files.delete(dir().resolve("old.md"));
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            assertThat(deleted).extracting(d -> d.panel().value() + " " + d.file())
                    .containsExactlyInAnyOrder("d spec.md", "s old.md");
            assertThat(deleted).as("no edits since: the panels go").allMatch(d -> d.remove().getAsBoolean());
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(dir().resolve("old.md")).as("not written again while its panel is being removed").doesNotExist();
            store.changed(open, "typed after the report");
            assertThat(deleted.getFirst().panel().equals(open) ? deleted.getFirst() : deleted.getLast())
                    .as("edits typed since keep the panel").matches(d -> !d.remove().getAsBoolean());
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(Files.readString(dir().resolve("spec.md"))).as("their save writes the file again")
                    .isEqualTo("typed after the report");
        }
    }

    /// An outside edit of a closed panel's file is taken at once, with no report since no editor shows it, and no copy
    /// is kept aside.
    @Test
    void aClosedPanelTakesAnOutsideEditAtOnce() throws Exception {
        final PanelId id = new PanelId("c");
        final List<PanelTexts.Outside> outside = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onOutsideChange(outside::add);
            store.load();
            store.savePanels(List.of(), List.of(new PanelState(id, "spec", "", "")));
            store.changed(id, "v1");
            store.saveNow().get(5, TimeUnit.SECONDS);
            writeOutside(dir().resolve("spec.md"), "v2 from the IDE");
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            assertThat(outside).as("no editor shows it to ask").isEmpty();
            assertThat(store.load(id)).isEqualTo("v2 from the IDE");
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(names()).as("taken, not kept aside").containsExactly("spec.md");
    }

    /// A document deleted outside is reported so its panel closes, with no warning notice, and closing the panel does
    /// not bring the document or its folder back.
    @Test
    void aDocumentDeletedOutsideIsReportedForItsPanelToCloseAndNotWrittenAgain() throws Exception {
        final Path day = Files.createDirectories(home.resolve("SCRATCHPAD").resolve("2026-10-14"));
        final Path doc = Files.writeString(day.resolve("ALPHA.md"), "# day");
        final PanelId id = new PanelId("x");
        final PanelId own = new PanelId("o");
        final List<String> notices = new CopyOnWriteArrayList<>();
        final List<PanelTexts.Deleted> deleted = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onNotice(notices::add);
            store.onDeleted(deleted::add);
            store.load();
            assertThat(store.open(id, doc).get(5, TimeUnit.SECONDS)).isEqualTo(PanelTexts.Opened.BOUND);
            store.savePanels(List.of(new PanelState(id, "ALPHA", "", ""), new PanelState(own, "spec", "", "")),
                    List.of());
            store.changed(own, "mine");
            store.saveNow().get(5, TimeUnit.SECONDS);

            Files.delete(doc);
            Files.delete(day);
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            assertThat(deleted).extracting(d -> d.panel().value() + " " + d.file()).containsExactly("x ALPHA.md");
            assertThat(notices).as("no warning: the panel closes instead").isEmpty();

            store.forget(id);
            store.savePanels(List.of(new PanelState(own, "spec", "", "")), List.of());
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(day).as("closing the document's panel does not bring its folder back").doesNotExist();
    }

    /// At the start, a document deleted while comando was closed leaves no panel, with a notice, unless the panel holds
    /// unsaved text.
    @Test
    void aDocumentDeletedWhileComandoWasClosedLeavesNoPanelUnlessItHasUnsavedText() throws Exception {
        final Path day = Files.createDirectories(home.resolve("SCRATCHPAD").resolve("2026-10-14"));
        final Path gone = day.resolve("READ-01-X.md");
        final Path alsoGone = day.resolve("ALPHA.md");
        Files.writeString(home.resolve("connections.json"), "[]");
        Files.writeString(home.resolve("sessions.json"), "[]");
        Files.writeString(home.resolve("panels.json"), """
                [{"id":"g","title":"READ-01-X","connection":"","session":"","file":"%s"},
                 {"id":"u","title":"ALPHA","connection":"","session":"","file":"%s","content":"typed, never saved"},
                 {"id":"p","title":"spec","connection":"","session":"","file":"spec.md"}]""".formatted(gone, alsoGone));
        final List<String> notices = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onNotice(notices::add);
            final Store.Loaded loaded = store.load();
            assertThat(loaded.panels()).extracting(p -> p.id().value()).containsExactly("u", "p");
            assertThat(store.load(new PanelId("u"))).isEqualTo("typed, never saved");
        }
        assertThat(notices).containsExactly("READ-01-X.md was deleted while comando was closed; its panel is gone");
    }

    /// A panel typed in and closed within one save interval still reaches its file with its text, the close ordering
    /// listing it among the closed.
    @Test
    void aNewPanelClosedBeforeItsFirstSaveStillReachesAFile() throws Exception {
        final PanelId kept = new PanelId("k");
        final PanelId quick = new PanelId("q");
        try (final Store store = new Store(home)) {
            store.load();
            store.savePanels(List.of(new PanelState(kept, "kept", "", "")), List.of());
            store.changed(kept, "x");
            store.saveNow().get(5, TimeUnit.SECONDS);

            // the reducer's order on close: the panel is still listed when forget runs, then it is among the closed
            store.savePanels(List.of(new PanelState(kept, "kept", "", ""), new PanelState(quick, "quick", "", "")),
                    List.of());
            store.changed(quick, "typed and closed within 800 ms");
            store.forget(quick);
            store.savePanels(List.of(new PanelState(kept, "kept", "", "")),
                    List.of(new PanelState(quick, "quick", "", "")));
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(Files.readString(dir().resolve("quick.md"))).isEqualTo("typed and closed within 800 ms");
    }

    /// When the panels folder refuses a write, the save reports the failure, a notice names the file, and the typed
    /// text survives a restart.
    @Test
    void aPanelFileThatCannotBeWrittenKeepsItsTextAcrossARestartAndTheUserIsTold() throws Exception {
        final PanelId id = new PanelId("n");
        final List<String> notices = new CopyOnWriteArrayList<>();
        Files.createDirectories(dir());
        final Set<PosixFilePermission> writable = Files.getPosixFilePermissions(dir());
        try {
            try (final Store store = new Store(home)) {
                store.onNotice(notices::add);
                store.load();
                store.savePanels(List.of(new PanelState(id, "spec", "", "")), List.of());
                Files.setPosixFilePermissions(dir(), PosixFilePermissions.fromString("r-xr-xr-x"));
                store.changed(id, "typed while panels/ refuses writes");
                assertThat(store.saveNow().get(5, TimeUnit.SECONDS)).as("⌘S says it failed").isNotNull();
            }
            assertThat(notices).as("the failure is not only in the log")
                    .anyMatch(n -> n.startsWith("Cannot write spec.md"));
        } finally {
            Files.setPosixFilePermissions(dir(), writable);
        }
        try (final Store store = new Store(home)) {
            store.load();
            assertThat(store.load(id)).isEqualTo("typed while panels/ refuses writes");
        }
    }

    /// A closed panel's file cannot be opened into another panel meanwhile, and reopening the panel gives it the text
    /// it had when it closed, written back to the same file.
    @Test
    void aReopenedPanelHasItsLastTextAndItsFileIsNeverBoundToAnotherPanel() throws Exception {
        final PanelId closing = new PanelId("c");
        final PanelState spec = new PanelState(closing, "spec", "", "");
        try (final Store store = new Store(home)) {
            store.load();
            store.savePanels(List.of(spec), List.of());
            store.changed(closing, "v1");
            store.saveNow().get(5, TimeUnit.SECONDS);

            store.changed(closing, "v2 typed just before closing");
            store.forget(closing);
            store.savePanels(List.of(), List.of(spec));
            assertThat(store.open(new PanelId("r"), dir().resolve("spec.md")).get(5, TimeUnit.SECONDS))
                    .isEqualTo(PanelTexts.Opened.alreadyOpen("spec.md"));
            store.savePanels(List.of(spec), List.of());
            assertThat(store.load(closing)).isEqualTo("v2 typed just before closing");
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(Files.readString(dir().resolve("spec.md"))).isEqualTo("v2 typed just before closing");
    }

    /// A panel closed while the panels folder refuses writes is still listed as closed after a restart, with the text
    /// typed before it closed.
    @Test
    void aClosedPanelWhoseFileCannotBeWrittenKeepsItsTextAcrossARestart() throws Exception {
        final PanelId kept = new PanelId("k");
        final PanelId closing = new PanelId("c");
        Files.createDirectories(dir());
        final Set<PosixFilePermission> writable = Files.getPosixFilePermissions(dir());
        try {
            try (final Store store = new Store(home)) {
                store.load();
                store.savePanels(List.of(new PanelState(kept, "kept", "", ""),
                        new PanelState(closing, "closing", "", "")), List.of());
                store.changed(closing, "v1");
                store.saveNow().get(5, TimeUnit.SECONDS);
                Files.setPosixFilePermissions(dir(), PosixFilePermissions.fromString("r-xr-xr-x"));
                store.changed(closing, "typed, then closed while panels/ refuses writes");
                store.forget(closing);
                store.savePanels(List.of(new PanelState(kept, "kept", "", "")),
                        List.of(new PanelState(closing, "closing", "", "")));
                store.saveNow().get(5, TimeUnit.SECONDS);
            }
        } finally {
            Files.setPosixFilePermissions(dir(), writable);
        }
        try (final Store store = new Store(home)) {
            final Store.Loaded loaded = store.load();
            assertThat(loaded.panels()).extracting(PanelState::title).containsExactly("kept");
            assertThat(loaded.closed()).extracting(PanelState::title).containsExactly("closing");
            assertThat(store.load(closing)).isEqualTo("typed, then closed while panels/ refuses writes");
        }
    }

    /// A file already bound to one panel is refused to a second, which is told it is already open.
    @Test
    void aFileOpenInOnePanelIsNotBoundToASecond() throws Exception {
        try (final Store store = new Store(home)) {
            store.load();
            // put in the folder while comando runs: loose until the next start, so ⌘O binds it
            final Path spec = Files.writeString(Files.createDirectories(dir()).resolve("spec.md"), "# spec");
            assertThat(store.open(new PanelId("a"), spec).get(5, TimeUnit.SECONDS)).isEqualTo(PanelTexts.Opened.BOUND);
            assertThat(store.open(new PanelId("b"), spec).get(5, TimeUnit.SECONDS))
                    .isEqualTo(PanelTexts.Opened.alreadyOpen("spec.md"));
        }
    }

    /// A new panel titled like a closed panel whose file is still waiting to be written takes the next numbered name,
    /// so each file ends with its own panel's text.
    @Test
    void aNewPanelNeverTakesTheNameOfAClosedPanelStillWaitingToBeWritten() throws Exception {
        final PanelId closed = new PanelId("c");
        final PanelId fresh = new PanelId("f");
        Files.createDirectories(dir());
        final Set<PosixFilePermission> writable = Files.getPosixFilePermissions(dir());
        try (final Store store = new Store(home)) {
            store.load();
            store.savePanels(List.of(new PanelState(closed, "spec", "", "")), List.of());
            Files.setPosixFilePermissions(dir(), PosixFilePermissions.fromString("r-xr-xr-x"));
            try {
                store.changed(closed, "the closed panel's text");
                store.forget(closed);
                store.savePanels(List.of(), List.of(new PanelState(closed, "spec", "", "")));
                store.saveNow().get(5, TimeUnit.SECONDS);
            } finally {
                Files.setPosixFilePermissions(dir(), writable);
            }
            store.savePanels(List.of(new PanelState(fresh, "spec", "", "")),
                    List.of(new PanelState(closed, "spec", "", "")));
            store.changed(fresh, "the new panel's text");
            store.saveNow().get(5, TimeUnit.SECONDS);
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(names()).containsExactly("spec 2.md", "spec.md");
        assertThat(Files.readString(dir().resolve("spec.md"))).isEqualTo("the closed panel's text");
        assertThat(Files.readString(dir().resolve("spec 2.md"))).isEqualTo("the new panel's text");
    }

    /// Closing the store writes at once what a failed save left pending instead of waiting out the retry delay, and no
    /// write is left to land after the close returns.
    @Test
    void closingDropsAPendingRetryAndWritesNothingAfterItReturns() throws Exception {
        final PanelId id = new PanelId("q");
        Files.createDirectories(dir());
        final Set<PosixFilePermission> writable = Files.getPosixFilePermissions(dir());
        final Store store = new Store(home);
        long took;
        try {
            store.load();
            store.savePanels(List.of(new PanelState(id, "spec", "", "")), List.of());
            Files.setPosixFilePermissions(dir(), PosixFilePermissions.fromString("r-xr-xr-x"));
            try {
                store.changed(id, "v1");
                store.saveNow().get(5, TimeUnit.SECONDS);
            } finally {
                Files.setPosixFilePermissions(dir(), writable);
            }
            // a retry is now due in Store.RETRY_MILLIS; the close writes at once and must not wait for it
        } finally {
            final long start = System.nanoTime();
            store.close();
            took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        }
        assertThat(Files.readString(dir().resolve("spec.md"))).as("the close's own write").isEqualTo("v1");
        assertThat(took).as("close waited for the retry instead of dropping it").isLessThan(Store.RETRY_MILLIS / 2);
        assertThat(store.writerTerminated()).as("no write left to land after close").isTrue();
    }

    /// A panel renamed and closed within one save interval, with the folder refusing the move, is still listed as
    /// closed under its new title with the text it had.
    @Test
    void aPanelWhoseFileCannotBeNamedAtCloseKeepsItsTextAcrossARestart() throws Exception {
        final PanelId id = new PanelId("r");
        Files.createDirectories(dir());
        final Set<PosixFilePermission> writable = Files.getPosixFilePermissions(dir());
        try {
            try (final Store store = new Store(home)) {
                store.load();
                store.savePanels(List.of(new PanelState(id, "a", "", "")), List.of());
                store.changed(id, "v1");
                store.saveNow().get(5, TimeUnit.SECONDS);
                Files.setPosixFilePermissions(dir(), PosixFilePermissions.fromString("r-xr-xr-x"));
                // renamed and closed inside one save interval: the close must move a.md to b.md, which fails
                store.savePanels(List.of(new PanelState(id, "b", "", "")), List.of());
                store.changed(id, "v2, renamed and closed");
                store.forget(id);
                store.savePanels(List.of(), List.of(new PanelState(id, "b", "", "")));
                store.saveNow().get(5, TimeUnit.SECONDS);
            }
        } finally {
            Files.setPosixFilePermissions(dir(), writable);
        }
        try (final Store store = new Store(home)) {
            final Store.Loaded loaded = store.load();
            assertThat(loaded.closed()).extracting(PanelState::title).containsExactly("b");
            assertThat(store.load(id)).isEqualTo("v2, renamed and closed");
        }
    }

    /// When `panels.json` cannot be written the save reports it and posts a notice, and the write is tried again after
    /// the retry delay without another edit.
    @Test
    void aPanelsJsonThatCannotBeWrittenIsToldAndTriedAgain() throws Exception {
        final PanelId id = new PanelId("j");
        final List<String> notices = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onNotice(notices::add);
            store.load();
            store.saveNow().get(5, TimeUnit.SECONDS);
            // a non-empty directory where panels.json goes: the replacing move cannot remove it
            Files.delete(home.resolve("panels.json"));
            Files.createDirectory(home.resolve("panels.json"));
            Files.writeString(home.resolve("panels.json").resolve("keep"), "x");
            store.savePanels(List.of(new PanelState(id, "spec", "", "")), List.of());
            store.changed(id, "text");
            assertThat(store.saveNow().get(5, TimeUnit.SECONDS)).isNotNull();
            assertThat(notices).anyMatch(n -> n.startsWith("Cannot write panels.json"));

            Files.delete(home.resolve("panels.json").resolve("keep"));
            Files.delete(home.resolve("panels.json"));
            Await.until("panels.json, tried again without another edit",
                    () -> Files.isRegularFile(home.resolve("panels.json")));
            assertThat(Files.readString(home.resolve("panels.json"))).contains("spec.md");
        }
    }

    /// A file opened from outside the panels folder is read and written in place, keeps its name when its panel is
    /// renamed, reports outside edits, and is neither deleted when blanked and closed nor left with temporary files
    /// beside it.
    @Test
    void aFileElsewhereOpensInAPanelAndIsNeverRenamedOrDeletedByComando() throws Exception {
        final Path day = Files.createDirectories(home.resolve("SCRATCHPAD").resolve("2026-10-14"));
        final Path doc = Files.writeString(day.resolve("READ-01-X.md"), "# read me");
        final PanelId id = new PanelId("x");
        final List<PanelTexts.Outside> outside = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onOutsideChange(outside::add);
            store.load();
            assertThat(store.open(id, doc).get(5, TimeUnit.SECONDS)).isEqualTo(PanelTexts.Opened.BOUND);
            assertThat(store.load(id)).isEqualTo("# read me");
            assertThat(store.document(id)).as("shows as its own language, Markdown rendered first").isTrue();
            store.savePanels(List.of(new PanelState(id, "READ-01-X", "", "")), List.of());
            store.changed(id, "# read me\n\nedited in comando");
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(Files.readString(doc)).isEqualTo("# read me\n\nedited in comando");

            store.savePanels(List.of(new PanelState(id, "renamed tab", "", "")), List.of());
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(doc).as("a file elsewhere keeps its name").exists();

            writeOutside(doc, "edited by Claude");
            store.checkFilesNow().get(5, TimeUnit.SECONDS);
            assertThat(outside).singleElement().extracting(PanelTexts.Outside::text).isEqualTo("edited by Claude");
            assertThat(outside.getFirst().take().getAsBoolean()).isTrue();

            store.changed(id, "");
            store.forget(id);
            store.savePanels(List.of(), List.of());
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        assertThat(doc).as("blank, but not comando's to delete").exists();
        assertThat(Files.readString(home.resolve("panels.json"))).doesNotContain("READ-01-X");
        try (final Stream<Path> files = Files.list(day)) {
            assertThat(files.map(p -> p.getFileName().toString())).as("no temporary files left")
                    .containsExactly("READ-01-X.md");
        }
    }

    /// A panel bound to a file elsewhere comes back on that file after a restart with the text saved, and nothing is
    /// copied into the panels folder.
    @Test
    void aPanelOnAFileElsewhereComesBackOnThatFileAfterARestart() throws Exception {
        final Path doc = Files.writeString(Files.createDirectories(home.resolve("SCRATCHPAD")).resolve("PLAN.md"),
                "# plan");
        final PanelId id = new PanelId("p");
        try (final Store store = new Store(home)) {
            store.load();
            store.open(id, doc).get(5, TimeUnit.SECONDS);
            store.savePanels(List.of(new PanelState(id, "PLAN", "", "")), List.of());
            store.changed(id, "# plan v2");
            store.saveNow().get(5, TimeUnit.SECONDS);
        }
        try (final Store store = new Store(home)) {
            store.load();
            assertThat(store.load(id)).isEqualTo("# plan v2");
            assertThat(store.file(id)).contains(doc);
        }
        assertThat(Files.notExists(dir()) || !names().contains("PLAN.md")).as("nothing copied into panels/").isTrue();
    }

    /// A save of a document keeps its permissions, and so does a write from the diff window: a script stays executable.
    @Test
    void aSaveKeepsTheDocumentsPermissions() throws Exception {
        final Set<PosixFilePermission> mode = PosixFilePermissions.fromString("rwxr-xr-x");
        final Path script = Files.writeString(Files.createDirectories(home.resolve("bin")).resolve("run.sh"), "one");
        Files.setPosixFilePermissions(script, mode);
        final PanelId id = new PanelId("d");
        try (final Store store = new Store(home)) {
            store.load();
            store.open(id, script).get(5, TimeUnit.SECONDS);
            store.savePanels(List.of(new PanelState(id, "run.sh", "", "")), List.of());
            store.changed(id, "two");
            assertThat(store.saveNow().get(5, TimeUnit.SECONDS)).isNull();
            assertThat(Files.readString(script)).isEqualTo("two");
            assertThat(Files.getPosixFilePermissions(script)).isEqualTo(mode);

            assertThat(store.write(script, "three").get(5, TimeUnit.SECONDS)).isNull();
            assertThat(Files.readString(script)).isEqualTo("three");
            assertThat(Files.getPosixFilePermissions(script)).isEqualTo(mode);
        }
    }

    /// A document opened through a symbolic link is saved into the file the link names, and the link stays a link; an
    /// outside version of it is kept beside that file.
    @Test
    void aSaveThroughALinkWritesTheFileItNames() throws Exception {
        final Path real = Files.writeString(Files.createDirectories(home.resolve("real")).resolve("PLAN.md"), "one");
        final Path links = Files.createDirectories(home.resolve("links"));
        final Path link = Files.createSymbolicLink(links.resolve("PLAN.md"), real);
        final PanelId id = new PanelId("d");
        try (final Store store = new Store(home)) {
            store.load();
            store.open(id, link).get(5, TimeUnit.SECONDS);
            store.savePanels(List.of(new PanelState(id, "PLAN", "", "")), List.of());
            store.changed(id, "two");
            assertThat(store.saveNow().get(5, TimeUnit.SECONDS)).isNull();
            assertThat(link).isSymbolicLink();
            assertThat(Files.readString(real)).isEqualTo("two");

            store.changed(id, "three");
            writeOutside(real, "outside");
            assertThat(store.saveNow().get(5, TimeUnit.SECONDS)).isNull();
            assertThat(link).isSymbolicLink();
            assertThat(Files.readString(real)).isEqualTo("three");
            try (final Stream<Path> files = Files.list(real.getParent())) {
                assertThat(files.filter(p -> !p.equals(real)).toList()).singleElement().satisfies(aside -> {
                    assertThat(aside.getFileName().toString()).startsWith("PLAN (outside comando ");
                    assertThat(Files.readString(aside)).isEqualTo("outside");
                });
            }
        }
    }

    /// A text holding half of a surrogate pair is written by neither writer, never with a `?` in its place: the notice
    /// names the character and where it is, the file stays as it was, and the text is saved once the character is gone.
    @Test
    void aTextWithHalfAPairIsRefusedByBothWritersAndTheUserIsToldWhere() throws Exception {
        final String half = String.valueOf((char) 0xD83D);
        final Path doc = Files.writeString(Files.createDirectories(home.resolve("docs")).resolve("A.md"), "kept");
        final PanelId id = new PanelId("s");
        final List<String> notices = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onNotice(notices::add);
            store.load();
            store.open(id, doc).get(5, TimeUnit.SECONDS);
            store.savePanels(List.of(new PanelState(id, "A", "", "")), List.of());
            store.changed(id, "first line\nab" + half + "c");
            assertThat(store.saveNow().get(5, TimeUnit.SECONDS)).contains("U+D83D", "line 2, column 3");
            assertThat(notices).singleElement().asString().contains("A.md", "U+D83D", "line 2, column 3");
            assertThat(store.write(doc, half).get(5, TimeUnit.SECONDS)).contains("U+D83D", "line 1, column 1");
            assertThat(Files.readString(doc)).isEqualTo("kept");

            final String whole = "a whole pair " + Character.toString(0x1F600);
            store.changed(id, whole);
            assertThat(store.saveNow().get(5, TimeUnit.SECONDS)).isNull();
            assertThat(Files.readString(doc)).isEqualTo(whole);
        }
    }

    /// A save that ends in an unchecked exception leaves its panel unsaved: the other panels are still written, and the
    /// next save writes the text.
    @Test
    void aSaveThatFailsWithAnUncheckedExceptionIsTriedAgain() throws Exception {
        final PanelId one = new PanelId("1");
        final PanelId two = new PanelId("2");
        try (final Store store = new Store(home)) {
            store.onNotice(text -> {
                if (text.contains("changed outside comando")) {
                    throw new IllegalStateException("the listener failed");
                }
            });
            store.load();
            store.savePanels(List.of(new PanelState(one, "one", "", ""),
                    new PanelState(two, "two", "", "")), List.of());
            store.changed(one, "saved");
            store.saveNow().get(5, TimeUnit.SECONDS);

            store.changed(one, "mine");
            store.changed(two, "other");
            writeOutside(dir().resolve("one.md"), "outside");
            assertThat(store.saveNow().get(5, TimeUnit.SECONDS)).contains("the listener failed");
            assertThat(Files.readString(dir().resolve("two.md"))).isEqualTo("other");

            assertThat(store.saveNow().get(5, TimeUnit.SECONDS)).isNull();
            assertThat(Files.readString(dir().resolve("one.md"))).isEqualTo("mine");
        }
    }

    /// A panel opened on a file of the panels folder and forgotten before any list named it lets go of the file: its
    /// text is dropped, and another panel opens the file.
    @Test
    void aPanelForgottenBeforeItWasListedLetsGoOfItsFile() throws Exception {
        final PanelId dropped = new PanelId("dropped");
        final PanelId next = new PanelId("next");
        try (final Store store = new Store(home)) {
            store.load();
            // put in the folder while comando runs: at the start it would become a closed panel
            final Path file = Files.writeString(Files.createDirectories(dir()).resolve("spec.md"), "text");
            assertThat(store.open(dropped, file).get(5, TimeUnit.SECONDS)).isEqualTo(PanelTexts.Opened.BOUND);
            store.forget(dropped);
            assertThat(store.open(next, file).get(5, TimeUnit.SECONDS)).isEqualTo(PanelTexts.Opened.BOUND);
            assertThat(store.load(dropped)).isEmpty();
            assertThat(store.load(next)).isEqualTo("text");
        }
    }

    /// A closed document's count of edits goes with its text: a deletion reported before the close removes nothing
    /// after it.
    @Test
    void aClosedDocumentsCountOfEditsIsDropped() throws Exception {
        final Path doc = Files.writeString(Files.createDirectories(home.resolve("docs")).resolve("A.md"), "one");
        final PanelId id = new PanelId("d");
        final List<PanelTexts.Deleted> reports = new CopyOnWriteArrayList<>();
        try (final Store store = new Store(home)) {
            store.onDeleted(reports::add);
            store.load();
            store.open(id, doc).get(5, TimeUnit.SECONDS);
            store.savePanels(List.of(new PanelState(id, "A", "", "")), List.of());
            store.changed(id, "two");
            store.saveNow().get(5, TimeUnit.SECONDS);
            Files.delete(doc);
            store.checkNow().get(5, TimeUnit.SECONDS);
            assertThat(reports).hasSize(1);
            assertThat(reports.getFirst().remove().getAsBoolean()).isTrue();

            store.forget(id);
            store.savePanels(List.of(), List.of());
            store.saveNow().get(5, TimeUnit.SECONDS);
            assertThat(reports.getFirst().remove().getAsBoolean()).isFalse();
        }
    }

    /// A title becomes a safe file name: separators and colons turn into `-`, leading dots and edge spaces go, tabs
    /// become `-`, a blank title becomes `panel`, and the length is capped, between characters and never inside one.
    @Test
    void titlesBecomeSafeFileNames() {
        final String smile = Character.toString(0x1F600);
        final String upToTheCap = "a".repeat(PanelFiles.NAME_CHARS - 1);
        assertThat(PanelFiles.safe(upToTheCap + smile)).isEqualTo(upToTheCap);
        assertThat(PanelFiles.safe(upToTheCap.substring(1) + smile + "b")).isEqualTo(upToTheCap.substring(1) + smile);
        assertThat(PanelFiles.safe("a/b\\c:d")).isEqualTo("a-b-c-d");
        assertThat(PanelFiles.safe("  ..hidden  ")).isEqualTo("hidden");
        assertThat(PanelFiles.safe("tab\there")).isEqualTo("tab-here");
        assertThat(PanelFiles.safe("   ")).isEqualTo("panel");
        assertThat(PanelFiles.safe("x".repeat(200))).hasSize(PanelFiles.NAME_CHARS);
    }

    private static boolean same(final Path a, final Path b) {
        try {
            return Files.exists(a) && Files.isSameFile(a, b);
        } catch (final IOException _) {
            return false;
        }
    }

    /** Writes a file as another editor would, with a modification time comando has not seen. */
    private static void writeOutside(final Path f, final String text) throws Exception {
        Files.writeString(f, text);
        Files.setLastModifiedTime(f, FileTime.fromMillis(Files.getLastModifiedTime(f).toMillis() + 2_000));
    }

    private Path dir() {
        return home.resolve("panels");
    }

    private List<String> names() throws Exception {
        try (final Stream<Path> files = Files.list(dir())) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }
}
