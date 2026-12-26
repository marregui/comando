package dev.marregui.comando.ui.dialogs.resource;

import java.awt.Component;
import java.awt.Container;
import java.awt.Font;
import java.awt.Rectangle;
import java.awt.event.KeyEvent;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Stream;
import javax.swing.AbstractButton;
import javax.swing.DefaultListCellRenderer;
import javax.swing.InputMap;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPasswordField;
import javax.swing.JRootPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.ListCellRenderer;
import javax.swing.LookAndFeel;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import javax.swing.plaf.FontUIResource;

import com.formdev.flatlaf.FlatDarkLaf;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.KitRoot;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.StartMode;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.resource.Attribute;
import dev.marregui.comando.core.resource.ConnectionKind;
import dev.marregui.comando.core.resource.SessionKind;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.RecordingSink;
import dev.marregui.comando.testkit.States;
import dev.marregui.comando.ui.dialogs.sessions.StoredConversation;
import dev.marregui.comando.ui.kit.desktop.Platform;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.shell.ComandoUi;

import static org.assertj.core.api.Assertions.assertThat;

/// [ResourceDialog] edits one session or connection, guarding unsaved changes on every path that replaces the form.
/// - A stored change reaches the form except in fields the user changed.
/// - Every button is visible at the default size; the sessions' dialog edits one resource, with no list of its own.
/// - The connections' dialog lists them left of the form (record 201): a row picked fills the form, asking first about
///   unsaved changes; Add, Clone and Remove add a new one, copy one and remove one after asking.
/// - Enter saves and ⌘⏎ saves and assigns; Escape, the close button and opening another form ask before discarding.
/// - New and clone open their own form; reopening the resource being edited keeps the edits.
/// - Assign and Start save an unsaved form first and say so; an invalid form says why; Test reads the unsaved form.
/// - A connection pointed elsewhere keeps its password only when it was typed into the form, not carried as filled.
/// - A save the reducer would refuse, as while the session runs its checkpoint, keeps the form open with the reason.
/// - The working folder's own `.claude` settings are named under the context line, with the mode they set.
/// - The message shows the latest notice about the resource after the click.
/// - Only the model takes typed values; a new start on a stored conversation warns.
/// - A new session's folder and the folder chooser's start follow the focused panel, the last used, or home.
class ResourceDialogTest {

    /// `lab` at `h` with the stored password `s3cret`, beside `local`.
    private static final AppState LAB = States.twoPanels().withConnections(List.of(ConnectionState.closed(States.LOCAL),
            ConnectionState.closed(new ConnectionSpec("lab", "h", 5432, "sales", "app", "s3cret", false, "prefer"))));
    private static LookAndFeel previous;

    @BeforeAll
    static void flatLaf() throws Exception {
        previous = UIManager.getLookAndFeel();
        UIManager.setLookAndFeel(new FlatDarkLaf()); // the application's look: its sizes decide what fits
    }

    @AfterAll
    static void restore() throws Exception {
        UIManager.setLookAndFeel(previous);
    }

    /// [ResourceDialog#merge] keeps a field the user edited and takes a field the store changed while the form still
    /// holds what was filled, so a started session's new id and start mode arrive.
    @Test
    void aStartedSessionsNewIdReachesTheFormAndTheUsersEditStays() {
        final Map<String, String> filled = Map.of("name", "eden", "effort", "", "sessionId", "A", "startMode", "FORK");
        final Map<String, String> form =
                Map.of("name", "eden", "effort", "high", "sessionId", "A", "startMode", "FORK");
        final Map<String, String> stored =
                Map.of("name", "eden", "effort", "", "sessionId", "B", "startMode", "RESUME");

        assertThat(ResourceDialog.merge(form, filled, stored))
                .containsEntry("effort", "high")
                .containsEntry("sessionId", "B")
                .containsEntry("startMode", "RESUME");
    }

    /// When the user and the store both changed the same field, the user's value wins.
    @Test
    void aFieldTheUserChangedWinsOverTheStoredChange() {
        final Map<String, String> filled = Map.of("sessionId", "A");
        assertThat(ResourceDialog.merge(Map.of("sessionId", "C"), filled, Map.of("sessionId", "B")))
                .containsEntry("sessionId", "C");
    }

    /// Under FlatLaf, a fresh session, an imported session and a connection show all their action buttons at the
    /// default size, and the dialog has no add, clone, remove or import buttons and no resource list.
    @Test
    void everyButtonIsVisibleAtTheDefaultSize() {
        final ResourceDialog<SessionSpec> sessions = sessions(new RecordingSink());
        sessions.prepare(States.twoPanels(), "work");
        assertEveryButtonVisible(sessions.content(), "Start", "Open its panel", "Save", "…");
        assertThat(all(sessions.content(), AbstractButton.class,
                b -> List.of("Add", "Clone", "Remove", "Import…").contains(b.getText())))
                .as("the sidebar adds, clones, removes and imports; the dialog edits one resource").isEmpty();
        assertThat(all(sessions.content(), JList.class, _ -> true)).as("no list of resources").isEmpty();

        final AppState imported = AppState.initial(List.of(new PanelState(States.P1, "one", "", "imp")), List.of(),
                List.of(SessionState.closed(SessionSpec.imported("imp", "/tmp", "c0ffee"))));
        final ResourceDialog<SessionSpec> advanced = sessions(new RecordingSink());
        advanced.prepare(imported, "imp");
        assertEveryButtonVisible(advanced.content(), "Start", "Open its panel", "Save");

        final ResourceDialog<ConnectionSpec> connections = connections(new RecordingSink());
        connections.prepare(States.twoPanels(), "local");
        assertEveryButtonVisible(connections.content(), "Test", "Connect", "Assign to panel", "Save");
    }

    /// The default button is Save, and comando registers only Escape and the menu-shortcut Enter on the root pane.
    @Test
    void enterSavesAndCommandEnterSavesAndAssigns() {
        final ResourceDialog<SessionSpec> d = sessions(new RecordingSink());
        final JRootPane root = new JRootPane();
        d.install(root);
        assertThat(root.getDefaultButton().getText()).isEqualTo("Save");
        assertThat(registered(root)).as("the look's own ⌃⏎ presses the default button; comando adds Esc and ⌘⏎")
                .containsExactlyInAnyOrder(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                        KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, Platform.menuShortcutMask()));
    }

    /// Escape on a clean form asks nothing; on a dirty one it shows `Discard changes to work?` with Keep editing as the
    /// default; Keep editing keeps the edit and restores Save, Discard restores the stored values and sends no intent.
    @Test
    void escapeWithUnsavedChangesAsksInTheDialog() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<SessionSpec> d = sessions(sink);
        final JRootPane root = new JRootPane();
        d.install(root);
        d.prepare(States.twoPanels(), "work");
        d.escape();
        assertThat(confirmRow(d).isVisible()).isFalse();

        text(d, "name").setText("work 2");
        d.escape();
        assertThat(confirmRow(d).isVisible()).isTrue();
        assertThat(label(confirmRow(d)).getText()).isEqualTo("Discard changes to work?");
        assertThat(root.getDefaultButton().getText()).isEqualTo("Keep editing");

        click(d, "Keep editing", confirmRow(d));
        assertThat(confirmRow(d).isVisible()).isFalse();
        assertThat(text(d, "name").getText()).isEqualTo("work 2");
        assertThat(root.getDefaultButton().getText()).isEqualTo("Save");

        d.escape();
        click(d, "Discard", confirmRow(d));
        assertThat(text(d, "name").getText()).isEqualTo("work");
        assertThat(d.isDirty()).isFalse();
        assertThat(sink.intents()).isEmpty();
    }

    /// With unsaved edits, opening another session, a new one or a copy asks first: Keep editing keeps the edits,
    /// Escape keeps editing too, Discard opens the copy, and the question names `the new session` for an unsaved new
    /// form.
    @Test
    void openingOnAnotherResourceANewOneOrACopyAsksFirstWhenTheFormHasUnsavedChanges() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<SessionSpec> d = sessions(sink);
        final JRootPane root = new JRootPane();
        d.install(root);
        final AppState s = twoSessions();
        d.prepare(s, "eden");
        combo(d, "model").setSelectedItem("opus");
        text(d, "checkpoint").setText("/compact");

        d.prepare(s, "lane2");
        assertThat(label(confirmRow(d)).getText()).isEqualTo("Discard changes to eden?");
        assertThat(text(d, "name").getText()).isEqualTo("eden");
        click(d, "Keep editing", confirmRow(d));
        assertThat(text(d, "checkpoint").getText()).isEqualTo("/compact");
        assertThat(combo(d, "model").getSelectedItem()).isEqualTo("opus");
        assertThat(d.isDirty()).isTrue();

        d.prepareNew(s);
        d.escape();
        assertThat(text(d, "name").getText()).as("Esc keeps editing too").isEqualTo("eden");
        assertThat(d.isDirty()).isTrue();

        d.prepareClone(s, "lane2");
        click(d, "Discard", confirmRow(d));
        assertThat(text(d, "name").getText()).isEqualTo("lane2 copy");
        assertThat(text(d, "workDir").getText()).isEqualTo("/var");
        assertThat(d.isDirty()).isFalse();

        text(d, "name").setText("mine");
        d.prepare(s, "lane2");
        assertThat(label(confirmRow(d)).getText()).isEqualTo("Discard changes to the new session?");
        click(d, "Discard", confirmRow(d));
        assertThat(text(d, "name").getText()).isEqualTo("lane2");
        assertThat(sink.intents()).isEmpty();
    }

    /// The close button asks like Escape, Discard leaves a reopened dialog with the stored name, and a question already
    /// open when close is clicked stays and sends nothing.
    @Test
    void theCloseButtonAsksLikeEscSoAReopenedDialogHoldsNoUnsavedEdit() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<SessionSpec> d = sessions(sink);
        final JRootPane root = new JRootPane();
        d.install(root);
        final AppState s = twoSessions();
        d.prepare(s, "eden");
        text(d, "name").setText("mine");

        d.close();
        assertThat(label(confirmRow(d)).getText()).isEqualTo("Discard changes to eden?");
        click(d, "Discard", confirmRow(d));
        d.prepare(s, "eden");
        assertThat(text(d, "name").getText()).as("the stored name, not the edit").isEqualTo("eden");
        assertThat(d.isDirty()).isFalse();
        assertThat(sink.intents()).isEmpty();

        // a question open when the close button is clicked is answered with its safe button first
        text(d, "name").setText("mine");
        d.prepare(s, "lane2");
        d.close();
        assertThat(label(confirmRow(d)).getText()).isEqualTo("Discard changes to eden?");
        assertThat(sink.intents()).isEmpty();
    }

    /// New opens `new session` titled New session, a clone is named `… copy` with the original's folder and is new
    /// until saved, and an empty name opens a new form, sending no intent.
    @Test
    void newAndCloneOpenTheirOwnFormNotTheSelectedResource() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<SessionSpec> d = sessions(sink);
        final AppState s = twoSessions();
        d.prepare(s, "eden");

        assertThat(d.title()).isEqualTo("Session eden");

        d.prepareNew(s);
        assertThat(text(d, "name").getText()).isEqualTo("new session");
        assertThat(d.title()).isEqualTo("New session");

        d.prepareClone(s, "lane2");
        assertThat(text(d, "name").getText()).isEqualTo("lane2 copy");
        assertThat(text(d, "workDir").getText()).isEqualTo("/var");
        assertThat(d.title()).as("a copy is new until saved").isEqualTo("New session");

        d.prepare(s, "");
        assertThat(text(d, "name").getText()).as("no name: a new one").isEqualTo("new session");
        assertThat(sink.intents()).isEmpty();
    }

    /// Preparing the same resource again asks nothing and keeps the edit.
    @Test
    void openingOnTheResourceBeingEditedKeepsTheEdits() {
        final ResourceDialog<SessionSpec> d = sessions(new RecordingSink());
        final AppState s = twoSessions();
        d.prepare(s, "eden");
        text(d, "checkpoint").setText("/compact");
        d.prepare(s, "eden");
        assertThat(confirmRow(d).isVisible()).isFalse();
        assertThat(text(d, "checkpoint").getText()).isEqualTo("/compact");
    }

    /// Open its panel on a new form sends SaveSession with no previous name, then BindSession to the focused panel, and
    /// says `Saved and opened …`.
    @Test
    void assignOnANewFormSavesItFirstAndSaysSo() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<SessionSpec> d = sessions(sink);
        d.prepareNew(States.twoPanels());
        text(d, "name").setText("fresh");
        click(d, "Open its panel");

        assertThat(sink.intents()).hasSize(2);
        assertThat(sink.intents().getFirst()).isInstanceOfSatisfying(Intent.SaveSession.class, i -> {
            assertThat(i.previousName()).isEmpty();
            assertThat(i.spec().name()).isEqualTo("fresh");
        });
        assertThat(sink.intents().get(1)).isEqualTo(new Intent.BindSession(States.P1, "fresh"));
        assertThat(message(d).getText()).isEqualTo("Saved and opened fresh in its own panel");
    }

    /// A session without a working directory sends nothing and shows the reason in the danger colour.
    @Test
    void assignOnAnInvalidFormSaysWhyAndDoesNothing() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<SessionSpec> d = sessions(sink);
        d.prepare(States.twoPanels(), "work");
        text(d, "workDir").setText("");
        click(d, "Open its panel");
        assertThat(sink.intents()).isEmpty();
        assertThat(message(d).getText()).isEqualTo("workDir is empty");
        assertThat(message(d).getForeground()).isEqualTo(Theme.DANGER);
    }

    /// An unchanged form sends only BindSession and says `Opened … in its own panel`.
    @Test
    void assignOnAnUnchangedFormOnlyBinds() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<SessionSpec> d = sessions(sink);
        d.prepare(States.twoPanels(), "work");
        click(d, "Open its panel");
        assertThat(sink.intents()).containsExactly(new Intent.BindSession(States.P1, "work"));
        assertThat(message(d).getText()).isEqualTo("Opened work in its own panel");
    }

    /// Test sends TestConnection with the typed host and does not save.
    @Test
    void testReadsTheUnsavedForm() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<ConnectionSpec> d = connections(sink);
        d.prepare(States.twoPanels(), "local");
        text(d, "host").setText("10.0.0.9");
        click(d, "Test");
        assertThat(sink.of(Intent.TestConnection.class)).singleElement()
                .satisfies(i -> assertThat(i.spec().host()).isEqualTo("10.0.0.9"));
        assertThat(sink.of(Intent.SaveConnection.class)).isEmpty();
    }

    /// A connection pointed at another host with its password typed again in the form keeps it: the save says the
    /// password was given, and the reducer keeps it on the new target (record 20, D2).
    @Test
    void aRetargetWithTheRetypedPasswordKeepsIt() {
        final Intent.SaveConnection save = retarget(true);
        assertThat(save.passwordGiven()).as("typed into the password field").isTrue();
        assertThat(applied(save).password()).isEqualTo("s3cret");
    }

    /// A connection pointed at another host whose password field was left as the form filled it drops the password:
    /// the save says it was not given, and the reducer drops it, with a notice to enter it again (record 20, D2).
    @Test
    void aRetargetWithoutATypedPasswordDropsIt() {
        final Intent.SaveConnection save = retarget(false);
        assertThat(save.passwordGiven()).as("carried as filled").isFalse();
        assertThat(applied(save).password()).isEmpty();
    }

    /// A save forgets what was typed: a password typed and saved for the same target does not count for a later save
    /// that points the connection elsewhere with the password left as it is.
    @Test
    void aSaveForgetsWhatWasTyped() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<ConnectionSpec> d = connections(sink);
        d.prepare(LAB, "lab");
        text(d, "password").setText("s3cret");
        click(d, "Save");
        d.prepare(LAB, "lab");
        text(d, "host").setText("elsewhere");
        click(d, "Save");
        assertThat(sink.of(Intent.SaveConnection.class)).extracting(Intent.SaveConnection::passwordGiven)
                .containsExactly(true, false);
    }

    /// Start on a dirty form sends SaveSession with the edit, then StartSession, and says `Saved and starting`.
    @Test
    void startWithUnsavedChangesSavesFirst() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<SessionSpec> d = sessions(sink);
        d.prepare(States.twoPanels(), "work");
        combo(d, "model").setSelectedItem("opus");
        click(d, "Start");
        assertThat(sink.intents()).hasSize(2);
        assertThat(sink.intents().getFirst())
                .isInstanceOfSatisfying(Intent.SaveSession.class, i -> assertThat(i.spec().model()).isEqualTo("opus"));
        assertThat(sink.intents().get(1)).isEqualTo(new Intent.StartSession("work"));
        assertThat(message(d).getText()).isEqualTo("Saved and starting");
    }

    /// After Connect, a notice older than the click is ignored, a later error about this connection shows in the danger
    /// colour despite a newer notice about another, and a later info replaces it in the muted colour.
    @Test
    void theMessageShowsTheLatestNoticeAboutTheResourceAfterTheClick() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<ConnectionSpec> d = connections(sink);
        final AppState s = States.twoPanels();
        d.prepare(s, "local");
        click(d, "Connect");
        final long nowMillis = System.currentTimeMillis();
        final String local = Notice.connection("local");

        final Notice stale = new Notice(Notice.Level.ERROR, "Connection local failed: earlier", nowMillis - 600_000,
                local);
        d.render(s.withNotices(stale, List.of(stale)));
        assertThat(message(d).getText()).isEqualTo("Connecting local");

        final Notice failed = new Notice(Notice.Level.ERROR, "Connection local failed: password authentication failed",
                nowMillis + 1_000, local);
        final Notice other = new Notice(Notice.Level.INFO, "Test lab: reachable", nowMillis + 2_000,
                Notice.connection("lab"));
        d.render(s.withNotices(other, List.of(stale, failed, other)));
        assertThat(message(d).getText()).isEqualTo("Connection local failed: password authentication failed");
        assertThat(message(d).getForeground()).isEqualTo(Theme.DANGER);

        final Notice tested = new Notice(Notice.Level.INFO, "Test local: reachable", nowMillis + 3_000, local);
        d.render(s.withNotices(tested, List.of(stale, failed, other, tested)));
        assertThat(message(d).getText()).isEqualTo("Test local: reachable");
        assertThat(message(d).getForeground()).isEqualTo(Theme.MUTED);
    }

    /// Only the model combo is editable; the conversation shows for every session, and choosing a new one on an
    /// imported one says the next start begins a new conversation, choosing its own again clearing that.
    @Test
    void onlyTheModelTakesTypedValuesAndNewOnAStoredConversationWarns() {
        final AppState s = AppState.initial(List.of(new PanelState(States.P1, "one", "", "")), List.of(),
                List.of(SessionState.closed(SessionSpec.imported("imp", "/tmp", "c0ffee")),
                        SessionState.closed(SessionSpec.fresh("n", "/tmp"))));
        final ResourceDialog<SessionSpec> d = sessions(new RecordingSink());
        d.prepare(s, "n");
        assertThat(combo(d, "model").isEditable()).isTrue();
        assertThat(combo(d, "effort").isEditable()).isFalse();
        assertThat(picker(d).isEditable()).isFalse();
        assertThat(isShownIn(picker(d), d.content())).isTrue();

        d.prepare(s, "imp");
        assertThat(isShownIn(picker(d), d.content())).isTrue();
        picker(d).setSelectedIndex(0);
        assertThat(message(d).getText())
                .isEqualTo("The next start begins a new conversation; the one before stays on disk");
        picker(d).setSelectedIndex(1);
        assertThat(message(d).getText()).isBlank();
    }

    /// A new session starts in the kit's folder, as the user's sessions do, with More folded (record 125). The form
    /// asks the name first; each empty choice shows the default it stands for, the kit's or Claude Code's model once a
    /// start reported it; a label with more to say carries the ⓘ and its text; the dialog says where every session
    /// runs and the permission mode the kit sets, which it does not ask, asks no budget, and an edit keeps a stored
    /// budget.
    @Test
    void aNewSessionStartsInTheKitsFolderAndTheFormSaysWhatItsDefaultsAre(@TempDir final Path kit) throws Exception {
        SwingUtilities.invokeAndWait(() -> aNewSessionIn(kit));
    }

    /// Save closes the dialog once the form is saved, the ⓘ's card with it; a form Save refuses stays open, card and
    /// all, with the reason. (The tests run headless, without the window: the card is what shows the close.)
    @Test
    void saveClosesTheDialogOnceSavedAndKeepsARefusedFormOpen() throws Exception {
        SwingUtilities.invokeAndWait(ResourceDialogTest::refusedThenSaved);
    }

    /// The connections' dialog, which lists them, stays open after Save, the ⓘ's card with it, the form on the saved
    /// connection and its row selected once the state holds it: Save closing it was a surprise (Miguel, 2026-12-09).
    @Test
    void saveKeepsTheListingDialogOpenOnTheSavedConnection() throws Exception {
        SwingUtilities.invokeAndWait(ResourceDialogTest::savedWithTheListingDialogOpen);
    }

    /// A session whose checkpoint runs takes no save (record 130): Save keeps the form open with the reason and sends
    /// nothing the reducer would drop, so the edit is not reported saved and lost.
    @Test
    void saveOnASessionRunningItsCheckpointKeepsTheFormOpenWithTheReason() {
        final SessionState work = SessionState.closed(SessionSpec.fresh("work", "/w"))
                .withStatus(Status.OPEN, "").withTurns(1, 1L).withCheckpointTurns(1);
        assertThat(work.isCheckpointing()).isTrue();
        final PanelId own = new PanelId("own");
        final AppState s = AppState.initial(List.of(new PanelState(own, "work", "", "work")), List.of(), List.of(work))
                .withFocused(own);
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<SessionSpec> d = sessions(sink);
        d.prepare(s, "work");
        text(d, "checkpoint").setText("/reflect --deep");
        click(d, "Save");
        assertThat(sink.of(Intent.SaveSession.class)).as("nothing sent the reducer would drop").isEmpty();
        assertThat(one(d.content(), JLabel.class, l -> "message".equals(l.getName())).getText())
                .isEqualTo("work runs its checkpoint; Save once it has ended");
    }

    /// The session dialog's context names the kit's permission mode; under it, a working folder with its own
    /// `.claude/settings.local.json` setting a mode is named, with that mode overriding the kit's (Claude Code reads
    /// the project's settings on top of the kit's); another folder without them clears the line.
    @Test
    void aWorkingFoldersOwnSettingsAreNamedUnderTheContextLine(@TempDir final Path work) throws Exception {
        final Path claude = Files.createDirectories(work.resolve(".claude"));
        Files.writeString(claude.resolve("settings.local.json"),
                "{\"permissions\": {\"defaultMode\": \"bypassPermissions\"}}");
        final ResourceDialog<SessionSpec> d = sessions(new RecordingSink());
        d.prepare(States.twoPanels(), "work");
        SwingUtilities.invokeAndWait(() -> text(d, "workDir").setText(work.toString()));
        Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> !d.projectShown().isEmpty());
        assertThat(d.projectShown()).contains("/settings.local.json on top of the kit's")
                .endsWith("its permissions: bypassPermissions (settings.local.json) overrides the kit's");
        final Path plain = Files.createDirectories(work.resolve("plain"));
        SwingUtilities.invokeAndWait(() -> text(d, "workDir").setText(plain.toString()));
        Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> d.projectShown().isEmpty());
    }

    /// The conversation is picked, never typed (record 125, 2026-10-31): a new session offers a new conversation first,
    /// then the ones stored on disk by title, folder and age, without those another session holds; how it is reached
    /// shows only beside a stored one. Picking one copies it, as an import does, and runs the session in its folder,
    /// More open to show it; Continue it resumes it instead.
    @Test
    void aStoredConversationIsPickedByWhatItIsAndCopiedOrContinued() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<SessionSpec> d = sessions(sink);
        final AppState s = States.twoPanels()
                .withSessions(List.of(SessionState.closed(SessionSpec.imported("held", "/tmp", "held-1"))));
        d.prepareNew(s);
        final long hourAgoMillis = System.currentTimeMillis() - 3_600_000L;
        d.offer(List.of(new StoredConversation("c0ffee-1", "/work/app", "main", "Broker release notes", "",
                hourAgoMillis, 10),
                new StoredConversation("held-1", "/tmp", "", "Held elsewhere", "", hourAgoMillis, 10),
                new StoredConversation("beef-2", "/work/jfrq", "", "", "why is the GC busy", hourAgoMillis, 10)));
        assertThat(rows(d)).containsExactly(ConversationField.NEW_ONE,
                ConversationField.label(
                        new StoredConversation("c0ffee-1", "/work/app", "main", "Broker release notes", "",
                                hourAgoMillis, 10),
                        System.currentTimeMillis()),
                ConversationField.label(new StoredConversation("beef-2", "/work/jfrq", "", "", "why is the GC busy",
                        hourAgoMillis, 10), System.currentTimeMillis()));
        assertThat(rows(d).get(1)).startsWith("Broker release notes · /work/app · ");
        assertThat(rows(d).get(2)).as("no title: its last prompt").startsWith("why is the GC busy · ");
        assertThat(isShownIn(combo(d, "startMode"), d.content())).as("nothing to continue or copy").isFalse();

        text(d, "name").setText("notes");
        picker(d).setSelectedIndex(1);
        assertThat(combo(d, "startMode").getSelectedItem()).isEqualTo(ConversationField.COPY);
        assertThat(text(d, "workDir").getText()).as("its folder").isEqualTo("/work/app");
        assertThat(isShownIn(text(d, "workDir"), d.content())).as("More open to show it").isTrue();
        click(d, "Save");
        final SessionSpec copied = sink.of(Intent.SaveSession.class).getLast().spec();
        assertThat(copied.claudeSessionId()).isEqualTo("c0ffee-1");
        assertThat(copied.startMode()).isEqualTo(StartMode.FORK);
        assertThat(copied.workDir()).isEqualTo("/work/app");

        d.prepareNew(s);
        d.offer(List.of(
                new StoredConversation("c0ffee-1", "/work/app", "main", "Broker release notes", "", hourAgoMillis,
                        10)));
        text(d, "name").setText("notes 2");
        picker(d).setSelectedIndex(1);
        combo(d, "startMode").setSelectedItem(ConversationField.CONTINUE);
        click(d, "Save");
        assertThat(sink.of(Intent.SaveSession.class).getLast().spec().startMode()).isEqualTo(StartMode.RESUME);
    }

    /// A saved session lists its own conversation, by its title once the stored ones are read, selected with how its
    /// next start reaches it; a new conversation keeps its id, as NEW did, for the next start to replace.
    @Test
    void aSavedSessionShowsItsOwnConversationAndANewOneKeepsItsId() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<SessionSpec> d = sessions(sink);
        final AppState s = States.twoPanels()
                .withSessions(List.of(SessionState.closed(SessionSpec.imported("imp", "/tmp", "c0ffee"))));
        d.prepare(s, "imp");
        assertThat(String.valueOf(picker(d).getSelectedItem())).isEqualTo("Its own · stored conversation c0ffee");
        assertThat(combo(d, "startMode").getSelectedItem()).as("an import copies at its first start")
                .isEqualTo(ConversationField.COPY);
        d.offer(List.of(new StoredConversation("c0ffee", "/tmp", "", "Broker release notes", "",
                System.currentTimeMillis(), 10)));
        assertThat(String.valueOf(picker(d).getSelectedItem())).startsWith("Its own · Broker release notes · ");

        picker(d).setSelectedIndex(0);
        assertThat(isShownIn(combo(d, "startMode"), d.content())).isFalse();
        click(d, "Save");
        final SessionSpec saved = sink.of(Intent.SaveSession.class).getLast().spec();
        assertThat(saved.startMode()).isEqualTo(StartMode.NEW);
        assertThat(saved.claudeSessionId()).isEqualTo("c0ffee");
    }

    /// With a button font large enough that Add, Clone and Remove need more than the list's least width, the list
    /// widens so that all three stay visible on one row: Remove once wrapped onto a row with no height (2026-12-09).
    @Test
    void theListsButtonsStayVisibleWithALargeFont() {
        final Object before = UIManager.get("Button.font");
        UIManager.put("Button.font", new FontUIResource(Font.SANS_SERIF, Font.PLAIN, 26));
        try {
            final ResourceDialog<ConnectionSpec> d = listed(new RecordingSink());
            d.prepare(LAB, "local");
            final JComponent content = d.content();
            content.setSize(content.getPreferredSize());
            layout(content);
            for (final String name : List.of("add", "clone", "remove")) {
                final JButton b = button(d, name);
                assertThat(isShownIn(b, content) && b.getVisibleRect().width == b.getWidth() && b.getWidth() > 0)
                        .as("%s visible", name).isTrue();
            }
        } finally {
            UIManager.put("Button.font", before);
        }
    }

    /// The connections' dialog lists `local` and `lab` left of the form, the one in the form selected, and every button
    /// of the list and the form is visible at the dialog's default size. A row picked fills the form; with unsaved
    /// changes the form asks first, the row staying on the one in the form until Discard.
    @Test
    void theConnectionsDialogListsThemAndARowPickedFillsTheForm() {
        final ResourceDialog<ConnectionSpec> d = listed(new RecordingSink());
        d.prepare(LAB, "local");
        final JList<?> list = resources(d);
        assertThat(listed(list)).containsExactly("local", "lab");
        assertThat(list.getSelectedValue()).isEqualTo("local");
        assertThat(list.getAccessibleContext().getAccessibleName()).isEqualTo("Connections");

        final JComponent content = d.content();
        content.setSize(content.getPreferredSize());
        assertThat(content.getWidth()).as("the list adds at least its width to the form's")
                .isGreaterThanOrEqualTo(ResourceDialog.DEFAULT_SIZE.width + ResourceDialog.LIST_WIDTH);
        layout(content);
        for (final String name : List.of("add", "clone", "remove")) {
            final JButton b = button(d, name);
            assertThat(isShownIn(b, content) && b.getVisibleRect().width == b.getWidth() && b.getWidth() > 0)
                    .as("%s visible", name).isTrue();
        }
        assertThat(all(content, AbstractButton.class, b -> "Connect".equals(b.getText()) && isShownIn(b, content)))
                .as("Open/Close in the form connects").hasSize(1);

        list.setSelectedIndex(1);
        assertThat(text(d, "name").getText()).isEqualTo("lab");
        assertThat(text(d, "host").getText()).isEqualTo("h");
        assertThat(d.title()).isEqualTo("Connection lab");

        text(d, "host").setText("elsewhere");
        list.setSelectedIndex(0);
        assertThat(confirmRow(d).isVisible()).isTrue();
        assertThat(label(confirmRow(d)).getText()).isEqualTo("Discard changes to lab?");
        assertThat(list.getSelectedValue()).as("the row stays on the form's while the question waits").isEqualTo("lab");
        assertThat(text(d, "host").getText()).isEqualTo("elsewhere");
        click(d, "Discard", confirmRow(d));
        assertThat(text(d, "name").getText()).isEqualTo("local");
        assertThat(list.getSelectedValue()).isEqualTo("local");
    }

    /// Add fills the form with a new connection, which Save adds and the list then shows; Clone fills it with an
    /// unsaved copy, which Save adds; Remove asks in the dialog, naming a disconnect first for an open connection, and
    /// sends `RemoveConnection` only on yes, leaving a new connection in the form. Clone and Remove need a stored one.
    @Test
    void theListsAddCloneAndRemoveAddCopyAndRemoveAConnection() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<ConnectionSpec> d = listed(sink);
        d.prepare(LAB, "lab");
        button(d, "add").doClick(0);
        assertThat(text(d, "name").getText()).isEqualTo("new connection");
        assertThat(resources(d).getSelectedValue()).as("no row: the new one is not stored").isNull();
        assertThat(button(d, "clone").isEnabled()).isFalse();
        assertThat(button(d, "remove").isEnabled()).isFalse();
        click(d, "Save");
        final Intent.SaveConnection added = sink.of(Intent.SaveConnection.class).getLast();
        assertThat(added.spec().name()).isEqualTo("new connection");
        d.render(new Reducer(new FakeClock()).apply(LAB, added).state());
        assertThat(listed(resources(d))).containsExactly("local", "lab", "new connection");

        d.prepare(LAB, "lab");
        button(d, "clone").doClick(0);
        assertThat(text(d, "name").getText()).isEqualTo("lab copy");
        assertThat(text(d, "host").getText()).isEqualTo("h");
        click(d, "Save");
        assertThat(sink.of(Intent.SaveConnection.class).getLast().spec().name()).isEqualTo("lab copy");

        final AppState open = LAB.withConnections(List.of(ConnectionState.closed(States.LOCAL),
                LAB.connection("lab").orElseThrow().with(Status.OPEN, "")));
        d.prepare(open, "lab");
        button(d, "remove").doClick(0);
        assertThat(confirmRow(d).isVisible()).isTrue();
        assertThat(all(confirmRow(d), JButton.class, JButton::isVisible).stream().map(JButton::getText))
                .containsExactlyInAnyOrder("Disconnect and remove", "Leave it");
        click(d, "Leave it", confirmRow(d));
        assertThat(sink.of(Intent.RemoveConnection.class)).as("left").isEmpty();

        d.prepare(LAB, "lab");
        button(d, "remove").doClick(0);
        assertThat(all(confirmRow(d), JButton.class, JButton::isVisible).stream().map(JButton::getText))
                .containsExactlyInAnyOrder("Remove", "Cancel");
        click(d, "Remove", confirmRow(d));
        assertThat(sink.of(Intent.RemoveConnection.class)).containsExactly(new Intent.RemoveConnection("lab"));
        assertThat(text(d, "name").getText()).as("the removed one leaves the form").isEqualTo("new connection");
    }

    /// The connection in the form removed elsewhere while it is edited: the form says so and offers to save it as new;
    /// Save shows the reducer's refusal instead of "Saved", sends nothing and keeps the edit; Save as new adds it back
    /// with the edit.
    @Test
    void aConnectionRemovedElsewhereWhileEditedIsRefusedAndOfferedAsNew() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<ConnectionSpec> d = listed(sink);
        d.prepare(LAB, "lab");
        text(d, "host").setText("elsewhere");
        final AppState gone = new Reducer(new FakeClock()).apply(LAB, new Intent.RemoveConnection("lab")).state();
        d.render(gone);
        assertThat(confirmRow(d).isVisible()).as("the form notices").isTrue();
        assertThat(label(confirmRow(d)).getText()).contains("lab was removed or renamed elsewhere");

        click(d, "Save");
        assertThat(message(d).getText()).isEqualTo("No connection called lab");
        assertThat(sink.of(Intent.SaveConnection.class)).as("nothing the reducer would drop").isEmpty();
        assertThat(text(d, "host").getText()).as("the edit kept").isEqualTo("elsewhere");
        assertThat(confirmRow(d).isVisible()).as("offered again").isTrue();

        click(d, "Save as new", confirmRow(d));
        final Intent.SaveConnection added = sink.of(Intent.SaveConnection.class).getLast();
        assertThat(added.previousName()).as("a new connection").isEmpty();
        final AppState after = new Reducer(new FakeClock()).apply(gone, added).state();
        assertThat(after.connection("lab").orElseThrow().spec().host()).isEqualTo("elsewhere");
        assertThat(message(d).getText()).isEqualTo("Saved lab");
    }

    /// A row pressed, a render arriving before the release (any state change does it), then the release: the form
    /// shows the row picked, as the render leaves a pending pick alone.
    @Test
    void aPickWithARenderBeforeTheReleaseIsKept() {
        final ResourceDialog<ConnectionSpec> d = listed(new RecordingSink());
        d.prepare(LAB, "local");
        final JList<?> list = resources(d);
        list.setValueIsAdjusting(true);
        list.setSelectedIndex(1);
        d.render(LAB);
        list.setValueIsAdjusting(false);
        assertThat(text(d, "name").getText()).isEqualTo("lab");
        assertThat(list.getSelectedValue()).isEqualTo("lab");
    }

    /// A row pressed, a render that adds a row elsewhere before the release, then the release: the rebuilt list keeps
    /// the pressed row by its name, and the form shows it.
    @Test
    void aPickWithARenderThatAddsARowBeforeTheReleaseIsKept() {
        final ResourceDialog<ConnectionSpec> d = listed(new RecordingSink());
        d.prepare(LAB, "local");
        final JList<?> list = resources(d);
        list.setValueIsAdjusting(true);
        list.setSelectedIndex(1);
        final List<ConnectionState> more = new ArrayList<>(LAB.connections());
        more.add(ConnectionState.closed(ConnectionSpec.questDbDefaults("zz")));
        d.render(LAB.withConnections(more));
        list.setValueIsAdjusting(false);
        assertThat(listed(list)).containsExactly("local", "lab", "zz");
        assertThat(text(d, "name").getText()).isEqualTo("lab");
        assertThat(list.getSelectedValue()).isEqualTo("lab");
    }

    /// A session gone while edited, renamed elsewhere (its conversation still held by the renamed one) or removed:
    /// Save as new forks the conversation, as Clone does, so two sessions never continue one conversation.
    @Test
    void aSessionGoneWhileEditedIsSavedAsNewOnAForkOfItsConversation() {
        final SessionSpec imp = new SessionSpec("imp", "/tmp", "", "", 0.0, "c0ffee", StartMode.RESUME,
                SessionSpec.DEFAULT_CHECKPOINT, "");
        final AppState s = States.twoPanels().withSessions(List.of(SessionState.closed(imp)));
        final Reducer reducer = new Reducer(new FakeClock());
        final Map<String, AppState> gone = new LinkedHashMap<>();
        gone.put("renamed", reducer.apply(s, new Intent.SaveSession("imp", imp.withName("imp2"))).state());
        gone.put("removed", reducer.apply(s, new Intent.RemoveSession("imp", "")).state());
        for (final Map.Entry<String, AppState> e : gone.entrySet()) {
            final RecordingSink sink = new RecordingSink();
            final ResourceDialog<SessionSpec> d = sessions(sink);
            d.prepare(s, "imp");
            d.render(e.getValue());
            click(d, "Save as new", confirmRow(d));
            final Intent.SaveSession saved = sink.of(Intent.SaveSession.class).getLast();
            assertThat(saved.previousName()).as(e.getKey()).isEmpty();
            final AppState after = reducer.apply(e.getValue(), saved).state();
            assertThat(after.session("imp").orElseThrow().spec().startMode()).as(e.getKey()).isEqualTo(StartMode.FORK);
            assertThat(after.sessions().stream().filter(x -> "c0ffee".equals(x.spec().claudeSessionId())
                    && x.spec().startMode() != StartMode.FORK)).as("%s: continuing c0ffee", e.getKey())
                    .hasSizeLessThan(2);
        }
    }

    /// While the form's connection is gone, Connect and Assign to panel refuse with the reason and send nothing, as
    /// Save does, and offer Save as new again.
    @Test
    void connectAndAssignOfAConnectionGoneWhileEditedAreRefused() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<ConnectionSpec> d = listed(sink);
        d.prepare(LAB, "lab");
        d.render(new Reducer(new FakeClock()).apply(LAB, new Intent.RemoveConnection("lab")).state());
        for (final String action : List.of("Connect", "Assign to panel")) {
            click(d, action);
            assertThat(message(d).getText()).as(action).isEqualTo("No connection called lab");
            assertThat(confirmRow(d).isVisible()).as(action).isTrue();
        }
        assertThat(sink.of(Intent.OpenConnection.class)).isEmpty();
        assertThat(sink.of(Intent.BindConnection.class)).isEmpty();
        assertThat(sink.of(Intent.SaveConnection.class)).isEmpty();
    }

    /// [ResourceDialog#chooserStart] takes the first non-blank entry of a path list; empty, separators only, or an
    /// invalid path with a NUL start in `user.home`.
    @Test
    void theFolderChooserOpensOnTheFieldsFirstFolderOrHome() {
        final String home = System.getProperty("user.home");
        assertThat(ResourceDialog.chooserStart("")).isEqualTo(Path.of(home));
        assertThat(ResourceDialog.chooserStart(File.pathSeparator)).as("separators only").isEqualTo(Path.of(home));
        assertThat(ResourceDialog.chooserStart(" " + File.pathSeparator + "/w/b")).isEqualTo(Path.of("/w/b"));
        assertThat(ResourceDialog.chooserStart("/w/a\0b")).as("no path").isEqualTo(Path.of(home));
    }

    private static AppState twoSessions() {
        return AppState.initial(List.of(new PanelState(States.P1, "one", "", "eden")), List.of(),
                List.of(SessionState.closed(SessionSpec.fresh("eden", "/tmp")),
                        SessionState.closed(SessionSpec.fresh("lane2", "/var"))));
    }

    /// The save the dialog sends when `lab` is pointed at `elsewhere`, its password typed again or left as filled.
    private static Intent.SaveConnection retarget(final boolean retype) {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<ConnectionSpec> d = connections(sink);
        d.prepare(LAB, "lab");
        assertThat(new String(((JPasswordField) text(d, "password")).getPassword()))
                .as("filled with the stored password").isEqualTo("s3cret");
        text(d, "host").setText("elsewhere");
        if (retype) {
            text(d, "password").setText("s3cret");
        }
        click(d, "Save");
        final Intent.SaveConnection save = sink.of(Intent.SaveConnection.class).getFirst();
        assertThat(save.spec().host()).isEqualTo("elsewhere");
        assertThat(save.spec().password()).as("the form's text is the same either way").isEqualTo("s3cret");
        return save;
    }

    /// The connection `save` leaves in the state, applied by the reducer.
    private static ConnectionSpec applied(final Intent.SaveConnection save) {
        return new Reducer(new FakeClock()).apply(LAB, save).state().connection("lab").orElseThrow().spec();
    }

    private static void aNewSessionIn(final Path kit) {
        final KitRoot before = KitRoot.current();
        KitRoot.use(KitRoot.plain(kit));
        SessionKind.INSTANCE.defaults(new SessionKind.Defaults("", "medium", "bypassPermissions"));
        SessionKind.INSTANCE.cliModel("claude-opus-5-5");
        try {
            final RecordingSink sink = new RecordingSink();
            final ResourceDialog<SessionSpec> d = sessions(sink);
            d.prepareNew(States.twoPanels());
            assertThat(text(d, "workDir").getText()).isEqualTo(kit.toString());
            assertThat(isShownIn(text(d, "workDir"), d.content())).as("More folded: the kit's folder needs no look")
                    .isFalse();
            assertThat(one(d.content(), JLabel.class, l -> "context".equals(l.getName())).getText())
                    .startsWith("Runs on folder ")
                    .contains("instance ").as("the kit's permission mode, read-only (record 7)")
                    .endsWith("permissions: bypassPermissions, runs every tool unasked (the kit's settings.json)");
            final List<String> order = SessionKind.INSTANCE.attributes().stream().map(Attribute::key).toList();
            assertThat(order.subList(0, 2)).as("the name first, then the conversation")
                    .containsExactly("name", "claudeSessionId");
            assertThat(shown(combo(d, "effort"))).isEqualTo("medium · the kit's default");
            assertThat(combo(d, "model").getClientProperty("JTextField.placeholderText"))
                    .as("an open choice shows it while empty")
                    .isEqualTo("claude-opus-5-5 · Claude Code's default");
            final JLabel name = one(d.content(), JLabel.class, l -> "about:name".equals(l.getName()));
            assertThat(name.getIcon()).as("the ⓘ").isNotNull();
            final JRootPane pane = new JRootPane();
            pane.getContentPane().add(d.content());
            pane.setSize(900, 700);
            layout(pane);
            final Attribute about = SessionKind.INSTANCE.attributes().getFirst();
            d.explain(name, about);
            assertThat(d.explainer().shown()).as("a click on the ⓘ shows the card").isEqualTo("name");
            assertThat(one(pane.getLayeredPane(), JTextArea.class, t -> "tab-card-topic".equals(t.getName())).getText())
                    .startsWith("A session is one ongoing line of work");
            d.explain(name, about);
            assertThat(d.explainer().shown()).as("a second click closes it").isNull();
            assertThat(all(d.content(), JTextField.class, t -> "budgetUsd".equals(t.getName()))).as("no budget asked")
                    .isEmpty();

            final AppState budgeted = States.twoPanels()
                    .withSessions(List.of(SessionState.closed(new SessionSpec("api", kit.toString(), "", "", 2.5, "",
                            StartMode.NEW, SessionSpec.DEFAULT_CHECKPOINT, ""))));
            d.prepare(budgeted, "api");
            combo(d, "effort").setSelectedItem("high");
            click(d, "Save");
            assertThat(sink.of(Intent.SaveSession.class).getLast().spec().budgetUsd()).as("a stored budget is kept")
                    .isEqualTo(2.5);
        } finally {
            SessionKind.INSTANCE.defaults(SessionKind.Defaults.NONE);
            SessionKind.INSTANCE.cliModel("");
            KitRoot.use(before);
        }
    }

    private static void refusedThenSaved() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<SessionSpec> d = sessions(sink);
        final JRootPane pane = new JRootPane();
        pane.getContentPane().add(d.content());
        pane.setSize(900, 700);
        layout(pane);
        d.prepare(States.twoPanels(), "work");
        final JLabel name = one(d.content(), JLabel.class, l -> "about:name".equals(l.getName()));
        final Attribute about = SessionKind.INSTANCE.attributes().getFirst();

        d.explain(name, about);
        final String dir = text(d, "workDir").getText();
        text(d, "workDir").setText("");
        click(d, "Save");
        assertThat(sink.of(Intent.SaveSession.class)).as("refused: nothing saved").isEmpty();
        assertThat(d.explainer().shown()).as("a refused form stays open").isEqualTo("name");

        text(d, "workDir").setText(dir);
        click(d, "Save");
        assertThat(sink.of(Intent.SaveSession.class)).hasSize(1);
        assertThat(d.explainer().shown()).as("saved: the dialog closes, its card with it").isNull();
    }

    // on the EDT whole: the card's own events there would lay out the tree this one is laying out
    private static void savedWithTheListingDialogOpen() {
        final RecordingSink sink = new RecordingSink();
        final ResourceDialog<ConnectionSpec> d = listed(sink);
        final JRootPane pane = new JRootPane();
        pane.getContentPane().add(d.content());
        pane.setSize(1100, 700);
        layout(pane);
        d.prepare(LAB, "");
        text(d, "name").setText("fresh");
        text(d, "host").setText("h2 ");
        final Attribute name = ConnectionKind.INSTANCE.attributes().stream().filter(a -> "name".equals(a.key()))
                .findFirst().orElseThrow();
        final JLabel label = one(d.content(), JLabel.class, l -> name.label().equals(l.getText()));
        d.explain(label, name);
        click(d, "Save");
        assertThat(sink.of(Intent.SaveConnection.class)).hasSize(1);
        assertThat(d.explainer().shown()).as("saved: the dialog stays open").isEqualTo("name");
        assertThat(d.title()).isEqualTo("Connection fresh");
        assertThat(text(d, "host").getText()).as("the form shows what was saved").isEqualTo("h2");
        assertThat(d.isDirty()).as("saved: switching rows asks nothing").isFalse();
    }

    private static ResourceDialog<ConnectionSpec> listed(final RecordingSink sink) {
        return new ResourceDialog<>(null, connectionConfig(), new ResourceDialog.Listing(new DefaultListCellRenderer(),
                Intent.RemoveConnection::new, "Disconnect"), sink);
    }

    private static JList<?> resources(final ResourceDialog<?> d) {
        return one(d.content(), JList.class, l -> "resources".equals(l.getName()));
    }

    private static List<Object> listed(final JList<?> list) {
        final List<Object> rows = new ArrayList<>();
        for (int i = 0; i < list.getModel().getSize(); i++) {
            rows.add(list.getModel().getElementAt(i));
        }
        return rows;
    }

    private static JButton button(final ResourceDialog<?> d, final String name) {
        return one(d.content(), JButton.class, b -> name.equals(b.getName()));
    }

    private static JComboBox<?> picker(final ResourceDialog<?> d) {
        return one(d.content(), JComboBox.class, c -> "claudeSessionId".equals(c.getName()));
    }

    private static List<String> rows(final ResourceDialog<?> d) {
        final JComboBox<?> c = picker(d);
        final List<String> rows = new ArrayList<>();
        for (int i = 0; i < c.getItemCount(); i++) {
            rows.add(String.valueOf(c.getItemAt(i)));
        }
        return rows;
    }

    /// What a combo shows for its selected value, as its renderer draws it.
    private static String shown(final JComboBox<String> c) {
        @SuppressWarnings("unchecked")
        final ListCellRenderer<Object> r = (ListCellRenderer<Object>) (ListCellRenderer<?>) c.getRenderer();
        final Component drawn = r.getListCellRendererComponent(new JList<>(), c.getSelectedItem(), -1, false, false);
        return ((JLabel) drawn).getText();
    }

    private static ResourceDialog<SessionSpec> sessions(final RecordingSink sink) {
        return new ResourceDialog<>(null, new ResourceDialog.Config<>(
                SessionKind.INSTANCE,
                s -> s.sessions().stream().map(SessionState::spec).toList(),
                s -> {
                    final Map<String, Status> m = new LinkedHashMap<>();
                    s.sessions().forEach(x -> m.put(x.name(), x.status()));
                    return m;
                },
                (previous, spec, _) -> new Intent.SaveSession(previous, spec),
                null,
                Intent.StartSession::new,
                Intent.StopSession::new,
                (s, name) -> new Intent.BindSession(s.focused(), name)), sink);
    }

    /// The keys bound with [JComponent#registerKeyboardAction]: the look binds action names, that call binds
    /// actions.
    private static List<KeyStroke> registered(final JRootPane root) {
        final InputMap map = root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW);
        final KeyStroke[] keys = map.keys();
        return keys == null ? List.of() : Stream.of(keys).filter(k -> !(map.get(k) instanceof String)).toList();
    }

    private static ResourceDialog<ConnectionSpec> connections(final RecordingSink sink) {
        return new ResourceDialog<>(null, connectionConfig(), sink);
    }

    private static ResourceDialog.Config<ConnectionSpec> connectionConfig() {
        return new ResourceDialog.Config<>(
                ConnectionKind.INSTANCE,
                s -> s.connections().stream().map(ConnectionState::spec).toList(),
                s -> {
                    final Map<String, Status> m = new LinkedHashMap<>();
                    s.connections().forEach(x -> m.put(x.name(), x.status()));
                    return m;
                },
                ComandoUi::saveConnection,
                Intent.TestConnection::new,
                Intent.OpenConnection::new,
                Intent.CloseConnection::new,
                (s, name) -> new Intent.BindConnection(s.focused(), name));
    }

    private static void assertEveryButtonVisible(final JComponent content, final String... expected) {
        content.setSize(ResourceDialog.DEFAULT_SIZE);
        layout(content);
        final List<AbstractButton> buttons = all(content, AbstractButton.class,
                b -> b.getText() != null && !b.getText().isEmpty() && isShownIn(b, content));
        assertThat(buttons).extracting(AbstractButton::getText).contains(expected);
        for (final JLabel hint : all(content, JLabel.class,
                l -> l.getName() != null && l.getName().startsWith("hint:") && isShownIn(l, content))) {
            assertThat(hint.getFontMetrics(hint.getFont()).stringWidth(hint.getText()))
                    .as("width of hint %s", hint.getText())
                    .isLessThanOrEqualTo(hint.getWidth());
        }
        for (final AbstractButton b : buttons) {
            final Rectangle visible = b.getVisibleRect();
            assertThat(b.getWidth()).as("width of %s", b.getText()).isPositive();
            assertThat(visible.width).as("visible width of %s", b.getText()).isEqualTo(b.getWidth());
            assertThat(visible.height).as("visible height of %s", b.getText()).isEqualTo(b.getHeight());
        }
    }

    private static void layout(final Container c) {
        c.doLayout();
        for (final Component child : c.getComponents()) {
            if (child instanceof Container sub) {
                layout(sub);
            }
        }
    }

    /// Visible here and in every parent up to `top`.
    private static boolean isShownIn(final Component c, final Component top) {
        for (Component x = c; x != null; x = x.getParent()) {
            if (!x.isVisible()) {
                return false;
            }
            if (x == top) {
                return true;
            }
        }
        return false;
    }

    private static <T extends Component> List<T> all(final Container root, final Class<T> type,
            final Predicate<T> match) {
        final List<T> out = new ArrayList<>();
        for (final Component c : root.getComponents()) {
            if (type.isInstance(c) && match.test(type.cast(c))) {
                out.add(type.cast(c));
            }
            if (c instanceof Container sub) {
                out.addAll(all(sub, type, match));
            }
        }
        return out;
    }

    private static <T extends Component> T one(final Container root, final Class<T> type, final Predicate<T> match) {
        final List<T> found = all(root, type, match);
        assertThat(found).as("one %s", type.getSimpleName()).hasSize(1);
        return found.getFirst();
    }

    /// Clicks a button of the dialog outside the question row.
    private static void click(final ResourceDialog<?> d, final String text) {
        final Container row = confirmRow(d);
        one(d.content(), JButton.class, b -> text.equals(b.getText()) && !isInside(b, row)).doClick(0);
    }

    /// Clicks a button of the question row.
    private static void click(final ResourceDialog<?> d, final String text, final Container row) {
        one(row, JButton.class, b -> text.equals(b.getText())).doClick(0);
    }

    private static boolean isInside(final Component c, final Container parent) {
        for (Component x = c; x != null; x = x.getParent()) {
            if (x == parent) {
                return true;
            }
        }
        return false;
    }

    private static JTextField text(final ResourceDialog<?> d, final String key) {
        return one(d.content(), JTextField.class, t -> key.equals(t.getName()));
    }

    @SuppressWarnings("unchecked")
    private static JComboBox<String> combo(final ResourceDialog<?> d, final String key) {
        return one(d.content(), JComboBox.class, c -> key.equals(c.getName()));
    }

    private static JLabel message(final ResourceDialog<?> d) {
        return one(d.content(), JLabel.class, l -> "message".equals(l.getName()));
    }

    private static Container confirmRow(final ResourceDialog<?> d) {
        return one(d.content(), Container.class, c -> "confirm".equals(c.getName()));
    }

    private static JLabel label(final Container row) {
        return all(row, JLabel.class, _ -> true).getFirst();
    }
}
