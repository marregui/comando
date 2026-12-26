package dev.marregui.comando.app;

import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Font;
import java.awt.Frame;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.KeyEventDispatcher;
import java.awt.KeyboardFocusManager;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.prefs.Preferences;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import javax.swing.AbstractButton;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;
import javax.swing.JToolTip;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.ToolTipManager;
import javax.swing.UIManager;
import javax.swing.text.BadLocationException;

import com.jediterm.terminal.ui.JediTermWidget;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;
import org.fife.ui.rsyntaxtextarea.TokenTypes;
import org.fife.ui.rtextarea.IconRowHeader;
import org.fife.ui.rtextarea.RTextScrollPane;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.comando.core.console.ConsoleRegistry;
import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.effect.EffectRouter;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Topic;
import dev.marregui.comando.core.port.Clock;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.TopicPort;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.testkit.RecordingPorts;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.action.Command;
import dev.marregui.comando.ui.kit.desktop.Platform;
import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.NamedTheme;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;
import dev.marregui.comando.ui.panels.theme.ThemeChooser;
import dev.marregui.comando.ui.shell.ComandoUi;
import dev.marregui.comando.ui.shell.ServerToggle;
import dev.marregui.comando.ui.shell.Setup;
import dev.marregui.comando.ui.widgets.transcript.render.TranscriptCanvas;

import static org.assertj.core.api.Assertions.assertThat;

/// The keyboard in a real window, with macOS's keys and with the other desktops', so CI on Linux checks that comando
/// there works as on a Mac. Either set of keys is chosen with [Platform#KEYS_PROPERTY], so both run on any desktop.
/// Needs a display: `./gradlew :app:uiTest` (on Linux under `xvfb-run`).
/// - each key is macOS's with Ctrl for ⌘, but for the few that would be another command's; no two commands share a key
/// - in the terminal Ctrl with a letter reaches the shell, as ⌃ does on macOS, and the commands' keys still work
/// - the editor's run keys run, and every text and the shortcuts table name this desktop's keys
/// - the welcome text names only menu items the bar has; every tooltip is one short line
/// - the theme is chosen beside New panel, every panel takes it at once, and the next window keeps it
@EnabledIfSystemProperty(named = "comando.uiTests", matches = "true")
class UiKeysTest {

    private static final int CTRL = InputEvent.CTRL_DOWN_MASK;
    private static final int ALT = InputEvent.ALT_DOWN_MASK;
    private static final int META = InputEvent.META_DOWN_MASK;
    private static final long WAIT_MILLIS = 15_000;

    /**
     * The keys that are not macOS's with Ctrl for ⌘ on the other desktops, and why: there Ctrl with a digit is a panel
     * (⌘1…⌘9), so the lower tabs (⌃1–⌃4) take Alt; Ctrl+⏎ is Run and Alt+⏎ Run as SQL, so the line to the terminal
     * (⌃⏎) takes Ctrl+Alt+⏎.
     */
    private static final Map<String, KeyStroke> MOVED = Map.of(
            "terminal.run", KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, CTRL | ALT),
            "view.session", KeyStroke.getKeyStroke(KeyEvent.VK_1, ALT),
            "view.approvals", KeyStroke.getKeyStroke(KeyEvent.VK_2, ALT),
            "view.terminal", KeyStroke.getKeyStroke(KeyEvent.VK_3, ALT),
            "view.results", KeyStroke.getKeyStroke(KeyEvent.VK_4, ALT));
    /** Window layouts saved here, apart from the replay test's node, whose window expects the default layout. */
    private static final String PREFS = "dev/marregui/comando-test-keys";
    /** Ctrl with these letters is a command's key on the other desktops (⌘'s), and a shell's in a terminal. */
    private static final int[] SHELL_LETTERS = {KeyEvent.VK_W, KeyEvent.VK_E, KeyEvent.VK_B, KeyEvent.VK_T,
            KeyEvent.VK_J,
            KeyEvent.VK_O, KeyEvent.VK_A, KeyEvent.VK_F, KeyEvent.VK_K, KeyEvent.VK_U, KeyEvent.VK_L, KeyEvent.VK_C};

    private final List<AutoCloseable> open = new ArrayList<>();
    private final String keys = System.getProperty(Platform.KEYS_PROPERTY);
    private final String prefs = System.getProperty("comando.prefsNode");
    /** The data root the windows opened next get, where they keep {@code settings.json}; none by default. */
    private Path windowHome;

    @AfterEach
    void tearDown() throws Exception {
        for (final AutoCloseable c : open) {
            c.close();
        }
        restore(Platform.KEYS_PROPERTY, keys);
        restore("comando.prefsNode", prefs);
        Preferences.userRoot().node(PREFS).removeNode();
        Theme.tint(Tint.TREASURE);
    }

    /// A document no session works in, a file opened to read, takes the whole height: the lower area and its divider
    /// hide. A lower tab asked for while it is in front (⌃1–⌃4) shows the lower area for that document from then on; a
    /// session's panel shows it at the height it had; another document opened later hides it again.
    @Test
    void aDocumentToReadTakesTheWholeHeightUntilTheLowerAreaIsAskedFor() throws Exception {
        final Window w = open("mac");
        settle(w);
        final JSplitPane split = await("the lower split", () -> find(w.frame(), JSplitPane.class,
                sp -> sp.getOrientation() == JSplitPane.VERTICAL_SPLIT).orElse(null), WAIT_MILLIS);
        final Component lowerArea = onEdt(split::getBottomComponent);
        final PanelId first = w.loop().state().focused();
        assertThat(onEdt(lowerArea::isVisible)).as("the session's panel shows the lower area").isTrue();

        final PanelId doc = new PanelId("doc-notes");
        w.loop().dispatch(new Intent.AddPanel(doc, "notes.md", true));
        w.loop().dispatch(new Intent.FocusPanel(doc));
        await("the document in front, the lower area hidden", () -> doc.equals(w.loop().state().focused())
                && !onEdtUnchecked(lowerArea::isVisible), WAIT_MILLIS);
        assertThat(onEdt(split::getDividerSize)).as("no divider to drag").isZero();

        // ⌃2
        w.loop().dispatch(new Intent.SelectLowerTab(LowerTab.APPROVALS));
        await("asked for: the lower area shows", () -> onEdtUnchecked(lowerArea::isVisible), WAIT_MILLIS);
        assertThat(onEdt(split::getDividerSize)).isPositive();
        assertThat(onEdt(() -> split.getHeight() - split.getDividerLocation())).as("at a height that shows it")
                .isGreaterThan(60);

        w.loop().dispatch(new Intent.FocusPanel(first));
        await("the session's panel", () -> first.equals(w.loop().state().focused()), WAIT_MILLIS);
        settle(w);
        assertThat(onEdt(lowerArea::isVisible)).isTrue();
        w.loop().dispatch(new Intent.FocusPanel(doc));
        await("the document again", () -> doc.equals(w.loop().state().focused()), WAIT_MILLIS);
        settle(w);
        assertThat(onEdt(lowerArea::isVisible)).as("asked for while this document was in front: it stays").isTrue();

        final PanelId plan = new PanelId("doc-plan");
        w.loop().dispatch(new Intent.AddPanel(plan, "plan.md", true));
        w.loop().dispatch(new Intent.FocusPanel(plan));
        await("another document hides it",
                () -> plan.equals(w.loop().state().focused()) && !onEdtUnchecked(lowerArea::isVisible), WAIT_MILLIS);
        w.loop().dispatch(new Intent.FocusPanel(first));
        await("back to the session's panel: shown", () -> onEdtUnchecked(lowerArea::isVisible), WAIT_MILLIS);
        assertThat(onEdt(() -> split.getHeight() - split.getDividerLocation())).isGreaterThan(60);
    }

    /// Reading a document, a session asks: the lower area shows while the request waits. Answering it takes the window
    /// to the asking session's panel, where the Session tab comes forward; back on the document it has its whole height
    /// again, the lower area and its divider hidden, and the Session tab is selected there too, since nothing waits.
    @Test
    void aDocumentBackFromAnsweringARequestElsewhereHasItsWholeHeightAgain() throws Exception {
        final Window w = open("mac");
        settle(w);
        final JSplitPane split = await("the lower split", () -> find(w.frame(), JSplitPane.class,
                sp -> sp.getOrientation() == JSplitPane.VERTICAL_SPLIT).orElse(null), WAIT_MILLIS);
        final Component lowerArea = onEdt(split::getBottomComponent);
        final String session = "asker";
        w.loop().dispatch(new Intent.SaveSession("", SessionSpec.fresh(session, "/tmp")));
        final PanelId asking = await("the session's own panel",
                () -> w.loop().state().panelsBoundToSession(session).stream()
                .map(PanelState::id).findFirst().orElse(null), WAIT_MILLIS);

        final PanelId doc = new PanelId("doc-read");
        w.loop().dispatch(new Intent.AddPanel(doc, "read.md", true));
        w.loop().dispatch(new Intent.FocusPanel(doc));
        await("the document in front, the lower area hidden", () -> doc.equals(w.loop().state().focused())
                && !onEdtUnchecked(lowerArea::isVisible), WAIT_MILLIS);

        w.loop().dispatch(new Intent.ApprovalRequested(new Approval(7L, session, ApprovalKind.TOOL, "Bash",
                "{}", "ls", 1L, "toolu_7")));
        await("a request waits: the lower area shows", () -> onEdtUnchecked(lowerArea::isVisible), WAIT_MILLIS);

        w.loop().dispatch(new Intent.ApprovalAnswered(7L, new ApprovalDecision.Deny("test")));
        await("answered: the asking session's panel", () -> asking.equals(w.loop().state().focused()), WAIT_MILLIS);
        settle(w);
        assertThat(w.loop().state().lowerTab()).isEqualTo(LowerTab.SESSION);

        w.loop().dispatch(new Intent.FocusPanel(doc));
        await("the document again", () -> doc.equals(w.loop().state().focused()), WAIT_MILLIS);
        settle(w);
        assertThat(onEdt(lowerArea::isVisible)).as("its whole height again").isFalse();
        assertThat(onEdt(split::getDividerSize)).as("no divider to drag").isZero();
        assertThat(w.loop().state().lowerTab()).as("nothing waits: Session").isEqualTo(LowerTab.SESSION);
    }

    /// The asking session's panel sits on the right side, so the document stays the main tabs' front panel throughout:
    /// the request shows the lower area while it waits; answered, the focus goes to the side panel and the document,
    /// still in front, hides the lower area again.
    @Test
    void aRequestAnsweredBesideADocumentLeavesItItsWholeHeight() throws Exception {
        final Window w = open("mac");
        settle(w);
        final JSplitPane split = await("the lower split", () -> find(w.frame(), JSplitPane.class,
                sp -> sp.getOrientation() == JSplitPane.VERTICAL_SPLIT).orElse(null), WAIT_MILLIS);
        final Component lowerArea = onEdt(split::getBottomComponent);
        final String session = "beside";
        w.loop().dispatch(new Intent.SaveSession("", SessionSpec.fresh(session, "/tmp")));
        final PanelId asking = await("the session's own panel",
                () -> w.loop().state().panelsBoundToSession(session).stream()
                .map(PanelState::id).findFirst().orElse(null), WAIT_MILLIS);
        // moved to the side first: a panel placed there takes the focus
        w.loop().dispatch(new Intent.PlacePanel(asking, true));
        await("on the side", () -> w.loop().state().panel(asking).map(PanelState::side).orElse(false), WAIT_MILLIS);
        final PanelId doc = new PanelId("doc-beside");
        w.loop().dispatch(new Intent.AddPanel(doc, "beside.md", true));
        w.loop().dispatch(new Intent.FocusPanel(doc));
        await("the document in front, the lower area hidden", () -> doc.equals(w.loop().state().focused())
                && !onEdtUnchecked(lowerArea::isVisible), WAIT_MILLIS);

        w.loop().dispatch(new Intent.ApprovalRequested(new Approval(17L, session, ApprovalKind.TOOL, "Bash",
                "{}", "ls", 1L, "toolu_17")));
        await("a request waits: the lower area shows", () -> onEdtUnchecked(lowerArea::isVisible), WAIT_MILLIS);
        w.loop().dispatch(new Intent.ApprovalAnswered(17L, new ApprovalDecision.Deny("test")));
        await("answered: the side panel focused", () -> asking.equals(w.loop().state().focused()), WAIT_MILLIS);
        settle(w);
        assertThat(onEdt(lowerArea::isVisible)).as("the document in front has its whole height").isFalse();
    }

    /// Every act of a session's menu in the sidebar is in the palette too: copy details, clone, remove; so is every act
    /// a connection's row menu had before the connections moved to their dialog (record 201), and the dialog itself.
    @Test
    void theSidebarMenusActsAreInThePalette() throws Exception {
        final Window w = open("mac");
        final List<String> ids = onEdt(() -> w.ui().commands().stream().map(Command::id).toList());
        assertThat(ids).contains("session.copyDetails", "session.clone", "session.remove", "connection.test",
                "connection.copyDetails", "connection.clone", "connection.remove", "connection.dialog");
    }

    /// Neither key map gives two commands one key, both bind the same commands, Quit is Ctrl+Q off macOS, and every
    /// other key differs from macOS's only by Ctrl for ⌘, except the moved ones, which are ⌃ keys on macOS.
    @Test
    void theOtherDesktopsKeysAreMacOssWithCtrlForCmdButForTheMovedOnesAndNoTwoCommandsShareAKey() throws Exception {
        Map<String, KeyStroke> mac;
        try (final Window w = open("mac")) {
            mac = keys(w);
        }
        open.clear();
        Map<String, KeyStroke> other;
        try (final Window w = open("linux")) {
            other = keys(w);
        }
        open.clear();
        assertThat(sharedKeys(mac)).as("mac keys").isEmpty();
        assertThat(sharedKeys(other)).as("linux keys").isEmpty();
        // on macOS the application menu owns ⌘Q; elsewhere Quit has a key of its own
        final KeyStroke quit = other.remove("app.quit");
        mac.remove("app.quit");
        if (!Platform.isMac()) {
            assertThat(quit).isEqualTo(KeyStroke.getKeyStroke(KeyEvent.VK_Q, CTRL));
        }

        assertThat(other.keySet()).as("the same commands have keys").containsExactlyInAnyOrderElementsOf(mac.keySet());
        final List<String> differ = new ArrayList<>();
        for (final Map.Entry<String, KeyStroke> e : mac.entrySet()) {
            final KeyStroke expected = MOVED.getOrDefault(e.getKey(), withCtrlForCmd(e.getValue()));
            if (!expected.equals(other.get(e.getKey()))) {
                differ.add(e.getKey() + ": macOS " + e.getValue() + ", expected " + expected + ", is "
                        + other.get(e.getKey()));
            }
        }
        assertThat(differ).isEmpty();
        for (final String id : MOVED.keySet()) {
            assertThat(mac.get(id).getModifiers() & CTRL).as(id + " is a ⌃ key on macOS").isNotZero();
        }
    }

    /// Every menu path the first panel's welcome text names on a fresh data root starts with an item the menu bar has.
    @Test
    void theWelcomeTextNamesOnlyMenuItemsTheBarHas() throws Exception {
        final Window w = open("mac", new ServerToggle() {
            @Override
            public String name() {
                return "QuestDB";
            }

            @Override
            public boolean isRunning() {
                return false;
            }

            @Override
            public void toggle() {
            }
        });
        // a command in no menu is grouped by its area ("Panels"), which is no menu of the bar
        final List<String> menus = onEdt(() -> {
            final List<String> names = new ArrayList<>();
            for (int i = 0; i < w.frame().getJMenuBar().getMenuCount(); i++) {
                names.add(w.frame().getJMenuBar().getMenu(i).getText());
            }
            return names;
        });
        final List<String> items = w.ui().commands().stream()
                .filter(c -> c.group() != null && menus.contains(c.group().split(" ▸ ")[0]))
                .map(c -> c.group() + " ▸ " + c.label()).toList();
        final List<String> named = new ArrayList<>();
        final Matcher m = Pattern.compile("\\b\\p{Lu}\\p{L}+ ▸ ").matcher(Welcome.TEXT);
        while (m.find()) {
            named.add(Welcome.TEXT.substring(m.start()));
        }
        assertThat(named).as("the welcome names menu items").isNotEmpty();
        for (final String path : named) {
            assertThat(items).as("a menu item at the start of: " + path.lines().findFirst().orElse(path))
                    .anyMatch(path::startsWith);
        }
    }

    /// The test window lies outside every screen's bounds and is still showing, so it is painted and given keys.
    @Test
    @EnabledIfSystemProperty(named = "comando.offScreen", matches = "true")
    void offScreenTheWindowIsOnNoScreenAndShowing() throws Exception {
        final Window w = open("mac");
        final Rectangle bounds = onEdt(w.frame()::getBounds);
        final List<Rectangle> screens = Stream.of(GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices())
                .map(d -> d.getDefaultConfiguration().getBounds()).toList();
        assertThat(screens).noneMatch(bounds::intersects);
        assertThat(onEdt(w.frame()::isShowing)).as("a real window, painted and given keys").isTrue();
    }

    /// With either key set, Ctrl with each shell letter reaches the terminal, not comando: ^W and ^T change no panel,
    /// ^B leaves the sidebar, ^E and ^F keep the keyboard in the terminal; the tab keys still switch tabs from there.
    @ParameterizedTest
    @ValueSource(strings = {"mac", "linux"})
    void inTheTerminalCtrlWithALetterReachesTheShellAndTheCommandsKeysStillWork(final String keys) throws Exception {
        final Window w = open(keys);
        final boolean mac = keys.equals("mac");
        focusEditor(w);
        press(w, KeyEvent.VK_3, mac ? CTRL : ALT); // the Terminal tab
        final Component shell = await("the terminal has the keyboard",
                () -> inTerminal(focusOwner(w)) ? focusOwner(w) : null, WAIT_MILLIS);
        final int panels = onEdt(() -> w.loop().state().panels().size());
        final boolean sidebar = onEdt(() -> sidebarShown(w.frame()));
        // a dispatcher added after comando's sees a key only when comando's claimed none, so the terminal gets it
        final List<Integer> reached = new CopyOnWriteArrayList<>();
        final KeyEventDispatcher after = e -> {
            if (e.getID() == KeyEvent.KEY_PRESSED && inTerminal(e.getComponent())) {
                reached.add(e.getKeyCode());
            }
            return false;
        };
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(after);
        try {
            for (final int code : SHELL_LETTERS) {
                press(w, code, CTRL);
            }
            settle(w);
        } finally {
            KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(after);
        }

        assertThat(reached).as("Ctrl with a letter reached the shell").containsExactlyElementsOf(boxed(SHELL_LETTERS));
        assertThat(onEdt(() -> w.loop().state().panels().size())).as("^W and ^T closed or opened no panel")
                .isEqualTo(panels);
        assertThat(onEdt(() -> sidebarShown(w.frame()))).as("^B left the sidebar").isEqualTo(sidebar);
        assertThat(inTerminal(focusOwner(w))).as("^E and ^F left the keyboard in the terminal").isTrue();

        // the commands' own keys still work from the terminal: the Session tab, then back to the terminal
        press(w, KeyEvent.VK_1, mac ? CTRL : ALT);
        await("the Session tab", () -> w.loop().state().lowerTab().kind() == LowerTab.Kind.SESSION, WAIT_MILLIS);
    }

    /// ⌘⏎ (Ctrl+Enter elsewhere) runs the block as one `RunText`; ⌃⏎ (Ctrl+Alt+Enter elsewhere) types the line into the
    /// shell and runs nothing more.
    @ParameterizedTest
    @ValueSource(strings = {"mac", "linux"})
    void theRunKeyRunsTheBlockAndTheTerminalKeyTypesTheLineIntoTheShell(final String keys) throws Exception {
        final Window w = open(keys);
        final boolean mac = keys.equals("mac");
        final RSyntaxTextArea editor = focusEditor(w);
        final String marker = "comando-keys-" + keys;
        SwingUtilities.invokeAndWait(() -> {
            editor.setText("echo " + marker);
            editor.setCaretPosition(0);
        });

        press(w, KeyEvent.VK_ENTER, mac ? META : CTRL); // Run
        await("Run sent the block", () -> w.intents().stream()
                .anyMatch(i -> i instanceof Intent.RunText r && r.text().contains(marker)), WAIT_MILLIS);
        final long runs = w.intents().stream().filter(i -> i instanceof Intent.RunText).count();

        focusEditor(w);
        press(w, KeyEvent.VK_ENTER, mac ? CTRL : CTRL | ALT); // Run in the terminal
        final JediTermWidget term = await("a terminal", () -> find(w.frame(), JediTermWidget.class).orElse(null),
                WAIT_MILLIS);
        await("the line reached the shell", () -> screen(term).contains(marker), WAIT_MILLIS);
        assertThat(w.intents().stream().filter(i -> i instanceof Intent.RunText).count()).as("no second run")
                .isEqualTo(runs);
    }

    /// A click on a block's mark in the gutter runs as ⌘⏎ does: the selection when it lies inside that block, the whole
    /// block when the selection is in another block; one `RunText` per click, none for a line without a mark.
    @Test
    void aClickOnABlocksMarkRunsTheSelectionInsideItOrTheWholeBlock() throws Exception {
        final Window w = open("mac");
        final RSyntaxTextArea editor = focusEditor(w);
        final String first = "First prompt alpha-mark.";
        final String second = "Second prompt beta-mark.";
        SwingUtilities.invokeAndWait(() -> {
            editor.setText(first + "\n\n" + second + "\n");
            final int at = editor.getText().indexOf("beta-mark");
            editor.select(at, at + "beta-mark".length());
        });
        final Component row = onEdt(() -> find(SwingUtilities.getAncestorOfClass(RTextScrollPane.class, editor),
                IconRowHeader.class).orElseThrow());
        final long before = runs(w);

        clickMark(row, editor, 2);
        await("the selection inside the block ran", () -> w.intents().stream()
                .anyMatch(i -> i instanceof Intent.RunText r && r.text().equals("beta-mark")), WAIT_MILLIS);

        SwingUtilities.invokeAndWait(() -> editor.select(0, 5));
        clickMark(row, editor, 2);
        await("the whole block ran", () -> w.intents().stream()
                .anyMatch(i -> i instanceof Intent.RunText r && r.text().equals(second)), WAIT_MILLIS);

        clickMark(row, editor, 1); // the blank line between the blocks has no mark
        SwingUtilities.invokeAndWait(() -> { });
        assertThat(runs(w) - before).as("one run per click on a mark").isEqualTo(2);
        assertThat(onEdt(editor::getSelectedText)).as("a selection elsewhere stays").isEqualTo("First");
    }

    /// The shortcuts table lists macOS glyphs such as `⌘⏎` and `⇧⌘P` with Mac keys, and names such as `Ctrl+Enter` and
    /// `Ctrl+Shift+P` with the other desktops' keys, never the other set.
    @ParameterizedTest
    @ValueSource(strings = {"mac", "linux"})
    void theShortcutsTableListsThisDesktopsKeys(final String keys) throws Exception {
        final Window w = open(keys);
        final boolean mac = keys.equals("mac");
        focusEditor(w);
        press(w, KeyEvent.VK_SLASH, (mac ? META : CTRL) | InputEvent.SHIFT_DOWN_MASK); // Keyboard shortcuts

        final String table = await("the shortcuts table", () -> w.loop().state().views().stream()
                .filter(v -> v.title().equals("Keyboard shortcuts") && v.spec() instanceof ViewSpec.Markdown)
                .map(v -> ((ViewSpec.Markdown) v.spec()).markdown()).findFirst().orElse(null), WAIT_MILLIS);
        if (mac) {
            assertThat(table).contains("| ⌘⏎ |", "| ⌃⏎ |", "| ⌃1 |", "| ⌘1 |", "| ⇧⌘P |").doesNotContain("Ctrl+");
        } else {
            assertThat(table).contains("| Ctrl+Enter |", "| Ctrl+Alt+Enter |", "| Alt+1 |", "| Ctrl+1 |",
                    "| Ctrl+Shift+P |")
                    .doesNotContain("⌘", "⌃", "⌥");
        }
    }

    /// Texts in the window that name a key use no ⌘, ⌃ or ⌥ glyph with the other desktops' keys, and no `Ctrl+` with
    /// macOS's.
    @ParameterizedTest
    @ValueSource(strings = {"mac", "linux"})
    void everyTextInTheWindowNamesThisDesktopsKeys(final String keys) throws Exception {
        final Window w = open(keys);
        settle(w);
        final List<String> texts = onEdt(() -> {
            final List<String> out = new ArrayList<>();
            texts(w.frame().getContentPane(), out);
            for (int i = 0; i < w.frame().getJMenuBar().getMenuCount(); i++) {
                texts(w.frame().getJMenuBar().getMenu(i), out);
            }
            return out;
        });
        final List<String> named = texts.stream().filter(t -> t.contains("⌘") || t.contains("⌃") || t.contains("Ctrl+"))
                .toList();
        assertThat(named).as("texts that name a key").isNotEmpty();
        if (keys.equals("linux")) {
            assertThat(named).as("macOS's glyphs on another desktop")
                    .noneMatch(t -> t.contains("⌘") || t.contains("⌃") || t.contains("⌥"));
        } else {
            assertThat(named).as("another desktop's names on macOS").noneMatch(t -> t.contains("Ctrl+"));
        }
    }

    /// Resting on a tab shows its card instead of a tooltip, read from the panel's text `SELECT 1;`; the card stays
    /// past the grace once the pointer goes into it and closes when the pointer leaves it.
    @Test
    void restingOnATabShowsItsCardWithTheTopicWhichClosesWhenThePointerLeavesIt() throws Exception {
        final List<String> sources = new CopyOnWriteArrayList<>();
        final Window w = open("mac", null, (_, source, _, done) -> {
            sources.add(source);
            done.accept(new Topic("Replaying the snapshot session", 1L, ""));
        });
        settle(w);
        final JTabbedPane tabs = await("the panel tabs",
                () -> find(w.frame(), JTabbedPane.class, t -> "workspace".equals(t.getName())).orElse(null),
                WAIT_MILLIS);
        // the first tab's panel holds a text to read its topic from
        onEdt(() -> {
            find((Container) tabs.getComponentAt(0), RSyntaxTextArea.class).orElseThrow()
                    .setText("-- the snapshot's queries\nSELECT 1;");
            return null;
        });
        final Rectangle tab = onEdt(() -> tabs.getUI().getTabBounds(tabs, 0));
        onEdt(() -> {
            tabs.dispatchEvent(new MouseEvent(tabs, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, tab.x + 8,
                    tab.y + tab.height / 2, 0, false));
            return null;
        });
        final JComponent card = await("the tab's card",
                () -> find(w.frame(), JComponent.class, c -> "tab-card".equals(c.getName()) && c.isShowing())
                .orElse(null), WAIT_MILLIS);
        final JTextArea topic = onEdt(() -> find(card, JTextArea.class, l -> "tab-card-topic".equals(l.getName()))
                .orElseThrow());
        await("the topic", () -> "Replaying the snapshot session".equals(topic.getText()), WAIT_MILLIS);
        assertThat(sources).singleElement().asString().contains("SELECT 1;");
        assertThat(onEdt(() -> tabs.getToolTipTextAt(0))).as("the card, not a tooltip").isNull();

        // the pointer goes on from the tab into the card: it stays past the grace
        onEdt(() -> {
            tabs.dispatchEvent(new MouseEvent(tabs, MouseEvent.MOUSE_EXITED, System.currentTimeMillis(), 0, -5, -5, 0,
                    false));
            card.dispatchEvent(new MouseEvent(card, MouseEvent.MOUSE_ENTERED, System.currentTimeMillis(), 0, 5, 5, 0,
                    false));
            return null;
        });
        Awaitility.await("the card staying").during(Duration.ofMillis(800)).atMost(Duration.ofSeconds(5))
                .until(() -> onEdt(card::isShowing));
        // and leaving the card closes it
        onEdt(() -> {
            card.dispatchEvent(new MouseEvent(card, MouseEvent.MOUSE_EXITED, System.currentTimeMillis(), 0, -5, 5, 0,
                    false));
            return null;
        });
        assertThat(onEdt(card::isShowing)).as("off the card, it closes").isFalse();
    }

    /// The theme swatch sits left of New panel with Graphite gold ticked by default; choosing Midnight blue sets the
    /// ground and Electric blue tint, keeps them in `settings.json`, repaints the report, sidebar, editor and panels at
    /// once with the editor's zoom kept, and the next window opens with it.
    @Test
    void theThemeIsChosenBesideNewPanelEveryPanelTakesItAndTheNextWindowKeepsIt(@TempDir final Path home)
            throws Exception {
        windowHome = home;
        final Path settings = home.resolve("settings.json");
        try {
            final Window w = open("mac");
            settle(w);
            final AbstractButton swatch = await("the theme button", () -> find(w.frame(), AbstractButton.class,
                    b -> "Choose the theme".equals(b.getAccessibleContext().getAccessibleName())).orElse(null),
                            WAIT_MILLIS);
            final List<String> row = onEdt(() -> Stream.of(swatch.getParent().getComponents())
                    .map(c -> ((JComponent) c).getAccessibleContext().getAccessibleName()).filter(Objects::nonNull)
                    .toList());
            assertThat(row).as(
                    "at the top right, left of New panel (record 104), the plots' button before it and no shell button")
                    .startsWith("Stop refreshing plots").endsWith("Choose the theme", "New panel")
                    .doesNotContain("Start the shell", "Stop the shell");
            assertThat(hoverTip(swatch)).as("hovered, the tooltip shows and names the theme")
                    .contains("Theme: " + NamedTheme.GRAPHITE_GOLD.label + ";");
            assertThat(onEdt(() -> find(w.frame(), AbstractButton.class,
                    b -> "Clear the Session tab".equals(b.getAccessibleContext().getAccessibleName()))))
                            .as("no Clear button").isEmpty();
            final List<String> help = onEdt(() -> {
                final JMenuBar bar = w.frame().getJMenuBar();
                final List<String> titles = new ArrayList<>();
                for (int i = 0; i < bar.getMenuCount(); i++) {
                    titles.add(bar.getMenu(i).getText());
                }
                assertThat(titles).as("Actions is Help now, after Find").containsExactly("Edit", "Find", "Help");
                return Stream.of(bar.getMenu(2).getMenuComponents()).filter(JMenuItem.class::isInstance).map(c
                        -> ((JMenuItem) c).getText()).toList();
            });
            assertThat(help).as("the palette, the connections' dialog (record 201) and the help; the theme, the shell, "
                    + "the plots and the server are buttons")
                    .containsExactly("Command palette", "Manage connections…", "Tutorial", "Keyboard shortcuts",
                            "Markdown sheet", "Show the log", "Show cdb's log", "Reveal comando folder");
            onEdt(() -> {
                swatch.doClick();
                return null;
            });
            // the chooser opens under the swatch, right-aligned with it, on the dark themes, the mode of the theme
            // chosen; the toggle turns the window to the twin of the theme chosen and each card into its twin in the
            // same place (record 128)
            final JPanel chooser = await("the theme chooser", () -> themeChooser(w.frame()).orElse(null), WAIT_MILLIS);
            assertThat(onEdt(() -> {
                final Point s = swatch.getLocationOnScreen();
                final Point at = chooser.getLocationOnScreen();
                return List.of(at.x + chooser.getWidth() - (s.x + swatch.getWidth()),
                        at.y - (s.y + swatch.getHeight()));
            })).as("under the swatch, its right edge on the swatch's").containsExactly(0, Theme.SPACE_XS);
            final List<JButton> cards = onEdt(() -> all(chooser, JButton.class).stream()
                    .filter(b -> b.getClass().getName().endsWith("ThemeChooser$Card")).toList());
            final List<NamedTheme> darkOnes = NamedTheme.builtIn().stream().filter(t -> !t.ground.light).toList();
            assertThat(onEdt(() -> cards.stream().map(b -> b.getAccessibleContext().getAccessibleName()).toList()))
                    .as("the dark themes").containsExactlyElementsOf(darkOnes.stream().map(t -> t.label).toList());
            assertThat(onEdt(() -> cards.stream().filter(b -> b.getToolTipText().contains("; the theme chosen"))
                    .map(b -> b.getAccessibleContext().getAccessibleName()).toList()))
                    .as("the theme chosen is marked").containsExactly(NamedTheme.GRAPHITE_GOLD.label);
            final JComponent modeSwitch = find(chooser, JComponent.class,
                    c -> "Dark or light".equals(c.getAccessibleContext().getAccessibleName())).orElseThrow();
            assertThat(onEdt(() -> modeSwitch.getAccessibleContext().getAccessibleDescription()))
                    .as("the switch starts at the theme chosen's mode")
                    .isEqualTo("Dark");
            // L, as a click on the switch: the knob slides, then the window turns to the twin
            onEdt(() -> {
                chooser.getActionMap().get("light").actionPerformed(null);
                return null;
            });
            assertThat(onEdt(() -> modeSwitch.getAccessibleContext().getAccessibleDescription())).isEqualTo("Light");
            await("the window turned light", () -> Theme.light() ? Boolean.TRUE : null, WAIT_MILLIS);
            // a dark theme without a twin, as the console's two, has no card under Light
            final List<String> twins = darkOnes.stream()
                    .flatMap(d -> NamedTheme.builtIn().stream().filter(t -> t.twin.map(d.id::equals).orElse(false))
                    .findFirst().stream()).map(t -> t.label).toList();
            assertThat(onEdt(() -> all(chooser, JButton.class).stream()
                    .filter(b -> b.getClass().getName().endsWith("ThemeChooser$Card"))
                    .map(b -> b.getAccessibleContext().getAccessibleName()).toList())).as("each slot's twin")
                    .containsExactlyElementsOf(twins);
            // the toggle turns the whole window to the twin of the theme chosen, the chooser open on it
            assertThat(onEdt(Theme::groundChosen)).as("the twin of graphite and gold, chosen").isEqualTo(Ground.PAPER);
            assertThat(onEdt(() -> UIManager.getColor("Panel.background"))).isEqualTo(Ground.PAPER.color);
            assertThat(onEdt(chooser::isShowing)).as("the chooser stays open").isTrue();
            assertThat(onEdt(() -> all(chooser, JButton.class).stream()
                    .filter(b -> b.getClass().getName().endsWith("ThemeChooser$Card")
                            && b.getToolTipText().contains("; the theme chosen"))
                            .map(b -> b.getAccessibleContext().getAccessibleName()).toList()))
                    .as("the twin marked").containsExactly(NamedTheme.PAPER_OCHRE.label);
            onEdt(() -> {
                chooser.getActionMap().get("dark").actionPerformed(null);
                return null;
            });
            await("back to graphite and gold", () -> Theme.groundChosen() == Ground.GRAPHITE ? Boolean.TRUE : null,
                    WAIT_MILLIS);
            assertThat(NamedTheme.chosen()).as("by default").contains(NamedTheme.GRAPHITE_GOLD);

            // a session bound to the panel, with a turn whose answer is its report, in the Session tab
            w.loop().dispatch(new Intent.SaveSession("", SessionSpec.fresh("gilt", "/tmp")));
            w.loop().dispatch(new Intent.BindSession(w.loop().state().focusedPanel().id(), "gilt"));
            onEdt(() -> {
                final Transcript t = w.transcripts().of("gilt");
                t.append(new Block.UserPrompt("go", "p", ""));
                t.append(new Block.AssistantText("m", 0, "# Result\n\nDone.", false, ""));
                t.append(new Block.TurnEnd(0.1, 1_000, 2, false, ""));
                t.changed();
                return null;
            });
            w.loop().dispatch(new Intent.SelectLowerTab(LowerTab.SESSION));
            settle(w);
            final TranscriptCanvas canvas = await("the transcript",
                    () -> find(w.frame(), TranscriptCanvas.class).orElse(null), WAIT_MILLIS);
            await("the turn on the canvas", () -> canvas.contentHeight() > 100, WAIT_MILLIS);
            assertThat(tintPixels(canvas, Tint.TREASURE)).as("the report's bar").isPositive();
            final RSyntaxTextArea editor = await("an editor shown",
                    () -> find(w.frame(), RSyntaxTextArea.class, Component::isShowing).orElse(null),
                    WAIT_MILLIS);
            final Font zoomed = onEdt(() -> {
                editor.setFont(editor.getFont().deriveFont(editor.getFont().getSize2D() + 4f));
                return editor.getFont();
            });

            final JButton midnight = onEdt(() -> all(chooser, JButton.class).stream()
                    .filter(b -> NamedTheme.MIDNIGHT_BLUE.label.equals(b.getAccessibleContext().getAccessibleName()))
                    .findFirst().orElseThrow());
            onEdt(() -> {
                midnight.doClick();
                return null;
            });
            // the theme is the window's at once, and the chooser stays open to try the next, the ring on it
            assertThat(onEdt(chooser::isShowing)).as("the chooser stays open on a choice").isTrue();
            assertThat(onEdt(() -> all(chooser, JButton.class).stream()
                    .filter(b -> b.getClass().getName().endsWith("ThemeChooser$Card")
                            && b.getToolTipText().contains("; the theme chosen"))
                            .map(b -> b.getAccessibleContext().getAccessibleName()).toList()))
                    .as("the theme just chosen marked").containsExactly(NamedTheme.MIDNIGHT_BLUE.label);
            onEdt(() -> {
                chooser.getActionMap().get("close").actionPerformed(null);
                return null;
            });
            assertThat(onEdt(chooser::isShowing)).as("Esc closes it, the last choice kept").isFalse();
            assertThat(Theme.groundChosen()).isEqualTo(Ground.MIDNIGHT);
            assertThat(Theme.tint()).isEqualTo(Tint.ELECTRIC_BLUE);
            assertThat(hoverTip(swatch)).as("the tooltip follows")
                    .contains("Theme: " + NamedTheme.MIDNIGHT_BLUE.label + ";");
            assertThat(setting(settings, "theme.ground")).as("kept in settings.json (record 106)")
                    .isEqualTo("MIDNIGHT");
            assertThat(setting(settings, "theme.tint")).as("kept").isEqualTo("ELECTRIC_BLUE");
            assertThat(tintPixels(canvas, Tint.ELECTRIC_BLUE)).as("the answer laid out again in the tint, at once")
                    .isPositive();
            assertThat(tintPixels(canvas, Tint.TREASURE)).isZero();
            final Color ground = Ground.MIDNIGHT.color;
            assertThat(UIManager.getColor("Panel.background")).as("the look's ground").isEqualTo(ground);
            assertThat(onEdt(() -> find(w.frame(), JList.class,
                    l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()))
                    .map(Component::getBackground).orElse(null))).as("the sidebar's list").isEqualTo(ground);
            assertThat(onEdt(editor::getBackground)).as("an editor").isEqualTo(ground);
            assertThat(onEdt(() -> find(w.frame(), JPanel.class, p -> p.isShowing() && p.isOpaque())
                    .map(Component::getBackground).orElse(null))).as("a panel").isEqualTo(ground);
            // the editor takes the theme's content palette, keeping its zoom (record 101)
            assertThat(onEdt(editor::getSelectionColor)).as("the editor's selection")
                    .isEqualTo(Theme.content().selection);
            assertThat(onEdt(() -> editor.getSyntaxScheme().getStyle(TokenTypes.RESERVED_WORD).foreground))
                    .as("keywords in the tint").isEqualTo(Tint.ELECTRIC_BLUE.body);
            assertThat(onEdt(editor::getFont)).as("the editor's zoom").isEqualTo(zoomed);
            assertThat(onEdt(() -> editor.getSyntaxScheme()
                    .getStyle(TokenTypes.COMMENT_DOCUMENTATION).font.getSize2D()))
                    .as("its scheme at the zoomed size").isEqualTo(zoomed.getSize2D());

            // the chooser again: it marks the theme chosen
            onEdt(() -> {
                swatch.doClick();
                return null;
            });
            final JPanel reopened = await("the theme chooser again",
                    () -> themeChooser(w.frame()).orElse(null), WAIT_MILLIS);
            final List<JButton> again = onEdt(() -> all(reopened, JButton.class).stream()
                    .filter(b -> b.getClass().getName().endsWith("ThemeChooser$Card")).toList());
            assertThat(onEdt(() -> again.stream().filter(b -> b.getToolTipText().contains("; the theme chosen"))
                    .map(b -> b.getAccessibleContext().getAccessibleName()).toList()))
                    .as("the chooser marks the theme chosen").containsExactly(NamedTheme.MIDNIGHT_BLUE.label);
            final JButton slate = again.stream()
                    .filter(b -> NamedTheme.SLATE_SILVER.label.equals(b.getAccessibleContext().getAccessibleName()))
                    .findFirst().orElseThrow();
            onEdt(() -> {
                slate.doClick();
                reopened.getActionMap().get("close").actionPerformed(null);
                return null;
            });
            assertThat(NamedTheme.chosen()).contains(NamedTheme.SLATE_SILVER);
            assertThat(setting(settings, "theme.ground")).isEqualTo("SLATE");
            assertThat(setting(settings, "theme.tint")).isEqualTo("SILVER");
            assertThat(tintPixels(canvas, Tint.SILVER)).as("the answer laid out again in it, at once").isPositive();

            final NamedTheme[] themes = NamedTheme.values();
            paintSheet(w, 3, Stream.of(themes).map(t -> t.label).toArray(String[]::new), i -> {
                Theme.ground(themes[i].ground);
                Theme.tint(themes[i].tint);
            }, Path.of("build/snapshots/themes.png"));

            // Clear, from the palette alone: it empties the Session tab once the turn has ended
            final Command clear = w.ui().commands().stream().filter(c -> "transcript.clear".equals(c.id())).findFirst()
                    .orElseThrow();
            assertThat(onEdt(() -> clear.enabled().getAsBoolean())).as("Clear offered for the ended turn").isTrue();
            onEdt(() -> {
                clear.run().run();
                return null;
            });
            assertThat(w.intents()).as("the Session tab cleared").contains(new Intent.ClearTranscript("gilt"));

            SwingUtilities.invokeAndWait(() -> {
                Theme.ground(Ground.GRAPHITE);
                Theme.tint(Tint.TREASURE);
            });
            open("mac");
            assertThat(NamedTheme.chosen()).as("a new window in the theme kept").contains(NamedTheme.SLATE_SILVER);

            // the gold kept before tints, under its old key and with no ground, opens in the theme of that gold
            Files.writeString(settings, "{\"theme.gold\": \"CHAMPAGNE\"}");
            open("mac");
            assertThat(NamedTheme.chosen()).as("the gold kept before themes").contains(NamedTheme.ESPRESSO_CHAMPAGNE);
        } finally {
            windowHome = null;
            SwingUtilities.invokeAndWait(() -> {
                Theme.ground(Ground.GRAPHITE);
                Theme.tint(Tint.TREASURE);
            });
        }
    }

    /// More than 20 tooltips are found in the window, each one line of at most 80 characters with no line break and no
    /// closing period (ui.md §1).
    @Test
    void everyTooltipInTheWindowIsOneShortLine() throws Exception {
        final Window w = open("mac");
        settle(w);
        final List<String> tips = onEdt(() -> {
            final List<String> out = new ArrayList<>();
            tips(w.frame().getContentPane(), out);
            for (int i = 0; i < w.frame().getJMenuBar().getMenuCount(); i++) {
                tips(w.frame().getJMenuBar().getMenu(i), out);
            }
            return out;
        });
        assertThat(tips).as("tooltips found").hasSizeGreaterThan(20);
        assertThat(tips).as("one line of at most 80 characters")
                .allSatisfy(t -> assertThat(t).doesNotContain("\n", "<br>").hasSizeLessThanOrEqualTo(80));
        assertThat(tips).as("no closing period").noneSatisfy(t -> assertThat(t.strip()).endsWith("."));
    }

    /** A key's value in a window's {@code settings.json}, as text; null when it has none. */
    private static String setting(final Path settings, final String key) throws IOException {
        final JsonNode v = Json.readTree(Files.readString(settings)).get(key);
        return v == null ? null : v.asString();
    }

    private static void restore(final String property, final String value) {
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, value);
        }
    }

    private static Map<String, KeyStroke> keys(final Window w) {
        final Map<String, KeyStroke> keys = new LinkedHashMap<>();
        for (final Command c : w.ui().commands()) {
            if (c.key() != null) {
                keys.put(c.id(), c.key());
            }
        }
        return keys;
    }

    /** The commands that share a key with another, grouped by key. */
    private static List<List<String>> sharedKeys(final Map<String, KeyStroke> keys) {
        final Map<KeyStroke, List<String>> byKey = keys.entrySet().stream()
                .collect(Collectors.groupingBy(Map.Entry::getValue, LinkedHashMap::new,
                        Collectors.mapping(Map.Entry::getKey, Collectors.toList())));
        return byKey.values().stream().filter(ids -> ids.size() > 1).toList();
    }

    private static long runs(final Window w) {
        return w.intents().stream().filter(i -> i instanceof Intent.RunText).count();
    }

    /// A left click in the gutter's icon row on {@code line}.
    private static void clickMark(final Component row, final RSyntaxTextArea editor, final int line) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            try {
                final int y = (int) editor.modelToView2D(editor.getLineStartOffset(line)).getCenterY();
                row.dispatchEvent(new MouseEvent(row, MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(),
                        InputEvent.BUTTON1_DOWN_MASK, 4, y, 1, false,
                        MouseEvent.BUTTON1));
                row.dispatchEvent(new MouseEvent(row, MouseEvent.MOUSE_RELEASED, System.currentTimeMillis(), 0, 4, y, 1,
                        false, MouseEvent.BUTTON1));
                row.dispatchEvent(new MouseEvent(row, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(), 0, 4, y, 1,
                        false, MouseEvent.BUTTON1));
            } catch (final BadLocationException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static Optional<JPanel> themeChooser(final JFrame frame) {
        return find(frame, JPanel.class, p -> p.isShowing() && ThemeChooser.TITLE.equals(p.getName()));
    }

    /**
     * The window painted once per label, half size, {@code cols} a row, each named: {@code choose} sets the window up
     * for the label at its index, on the EDT (records 99, 103).
     */
    private static void paintSheet(final Window w, final int cols, final String[] labels, final IntConsumer choose,
            final Path out) throws Exception {
        final BufferedImage sheet = onEdt(() -> {
            final Container pane = w.frame().getContentPane();
            final int cw = pane.getWidth() / 2;
            final int ch = pane.getHeight() / 2;
            final BufferedImage img = new BufferedImage(cols * cw, (labels.length + cols - 1) / cols * (ch + 22),
                    BufferedImage.TYPE_INT_RGB);
            final Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            for (int i = 0; i < labels.length; i++) {
                choose.accept(i);
                pane.validate();
                final int x = i % cols * cw;
                final int y = i / cols * (ch + 22);
                g.setColor(Color.BLACK);
                g.fillRect(x, y, cw, 22);
                g.setColor(Theme.TRANSCRIPT_TEXT);
                g.drawString(labels[i], x + 8, y + 15);
                final Graphics2D one = (Graphics2D) g.create(x, y + 22, cw, ch);
                one.scale(0.5, 0.5);
                pane.paint(one);
                one.dispose();
            }
            g.dispose();
            return img;
        });
        Files.createDirectories(out.getParent());
        ImageIO.write(sheet, "png", out.toFile());
    }

    /**
     * How many pixels of the canvas, painted as it stands, are {@code tint}'s highlight: the top of the report's bar.
     */
    private static int tintPixels(final TranscriptCanvas canvas, final Tint tint) throws Exception {
        return onEdt(() -> {
            final int width = 800;
            canvas.ensureLayout(width);
            canvas.setSize(width, canvas.contentHeight());
            final BufferedImage img = new BufferedImage(width, canvas.getHeight(), BufferedImage.TYPE_INT_RGB);
            final Graphics2D g = img.createGraphics();
            canvas.paint(g);
            g.dispose();
            int n = 0;
            for (int y = 0; y < img.getHeight(); y++) {
                for (int x = 0; x < img.getWidth(); x++) {
                    if ((img.getRGB(x, y) & 0xFFFFFF) == (tint.highlight.getRGB() & 0xFFFFFF)) {
                        n++;
                    }
                }
            }
            return n;
        });
    }

    private static void tips(final Component c, final List<String> out) {
        if (c instanceof JComponent j && j.getToolTipText() != null && !j.getToolTipText().isBlank()) {
            out.add(j.getToolTipText());
        }
        if (c instanceof JMenu m) {
            for (int i = 0; i < m.getItemCount(); i++) {
                final JMenuItem item = m.getItem(i);
                if (item != null) {
                    tips(item, out);
                }
            }
        }
        if (c instanceof Container k) {
            for (final Component child : k.getComponents()) {
                tips(child, out);
            }
        }
    }

    private static void texts(final Component c, final List<String> out) {
        if (c instanceof JComponent j && j.getToolTipText() != null) {
            out.add(j.getToolTipText());
        }
        if (c instanceof JLabel l && l.getText() != null) {
            out.add(l.getText());
        }
        if (c instanceof AbstractButton b && b.getText() != null) {
            out.add(b.getText());
        }
        if (c instanceof JMenu m) {
            for (int i = 0; i < m.getItemCount(); i++) {
                final JMenuItem item = m.getItem(i);
                if (item != null) {
                    texts(item, out);
                }
            }
        }
        if (c instanceof Container k) {
            for (final Component child : k.getComponents()) {
                texts(child, out);
            }
        }
    }

    private static KeyStroke withCtrlForCmd(final KeyStroke k) {
        final int m = k.getModifiers() & (InputEvent.SHIFT_DOWN_MASK | CTRL | ALT | META);
        return KeyStroke.getKeyStroke(k.getKeyCode(), (m & META) != 0 ? (m & ~META) | CTRL : m);
    }

    private static List<Integer> boxed(final int[] codes) {
        final List<Integer> out = new ArrayList<>(codes.length);
        for (final int c : codes) {
            out.add(c);
        }
        return out;
    }

    /** Gives the focused panel's editor the window's keyboard, as a click in it would. */
    private static RSyntaxTextArea focusEditor(final Window w) throws Exception {
        final RSyntaxTextArea editor = await("an editor", () -> find(w.frame(), RSyntaxTextArea.class).orElse(null),
                WAIT_MILLIS);
        SwingUtilities.invokeAndWait(editor::requestFocusInWindow);
        return await("the editor has the keyboard", () -> focusOwner(w) == editor ? editor : null, WAIT_MILLIS);
    }

    /** Presses {@code code} with {@code modifiers} in the component that has the keyboard, as a typist would. */
    private static void press(final Window w, final int code, final int modifiers) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            final Component target = focusOwner(w);
            assertThat(target).as("a component has the keyboard").isNotNull();
            final long now = System.currentTimeMillis();
            target.dispatchEvent(new KeyEvent(target, KeyEvent.KEY_PRESSED, now, modifiers, code,
                    KeyEvent.CHAR_UNDEFINED));
            target.dispatchEvent(new KeyEvent(target, KeyEvent.KEY_RELEASED, now, modifiers, code,
                    KeyEvent.CHAR_UNDEFINED));
        });
        settle(w);
    }

    /**
     * The component with the window's keyboard: its focus owner while the window is the desktop's active one, else the
     * one that gets the keyboard when it is. The tests never bring the process forward: on a desktop in use another
     * application takes the front back at any moment, which left the process without a focus owner mid-test. Keys go to
     * this component directly, and comando routes them by the component they are pressed in, so nothing here needs the
     * desktop's focus.
     */
    private static Component focusOwner(final Window w) {
        return onEdtUnchecked(() -> w.frame().getMostRecentFocusOwner());
    }

    private static boolean inTerminal(final Component c) {
        return c != null && (c instanceof JediTermWidget
                || SwingUtilities.getAncestorOfClass(JediTermWidget.class, c) != null);
    }

    /** The sidebar's own hide button shows only while the sidebar does; the rail has a show button instead. */
    private static boolean sidebarShown(final JFrame frame) {
        return find(frame, AbstractButton.class,
                b -> b.getToolTipText() != null && b.getToolTipText().startsWith("Hide the sidebar")).isPresent();
    }

    private static String screen(final JediTermWidget term) {
        return onEdtUnchecked(() -> term.getTerminalTextBuffer().getScreenLines());
    }

    /** Every component of {@code type} under {@code root}, in the tree's order. */
    private static <T extends Component> List<T> all(final Container root, final Class<T> type) {
        return onEdtUnchecked(() -> {
            final List<T> out = new ArrayList<>();
            collect(root, type, out);
            return out;
        });
    }

    private static <T extends Component> void collect(final Component c, final Class<T> type, final List<T> out) {
        if (type.isInstance(c)) {
            out.add(type.cast(c));
        }
        if (c instanceof Container k) {
            for (final Component child : k.getComponents()) {
                collect(child, type, out);
            }
        }
    }

    private static <T extends Component> Optional<T> find(final Container root, final Class<T> type) {
        return find(root, type, _ -> true);
    }

    private static <T extends Component> Optional<T> find(final Container root, final Class<T> type,
            final Predicate<T> match) {
        final AtomicReference<T> found = new AtomicReference<>();
        onEdtUnchecked(() -> {
            walk(root, type, match, found);
            return null;
        });
        return Optional.ofNullable(found.get());
    }

    private static <T extends Component> void walk(final Component c, final Class<T> type, final Predicate<T> match,
            final AtomicReference<T> found) {
        if (found.get() != null) {
            return;
        }
        if (type.isInstance(c) && c.isShowing() && match.test(type.cast(c))) {
            found.set(type.cast(c));
            return;
        }
        if (c instanceof Container k) {
            for (final Component child : k.getComponents()) {
                walk(child, type, match, found);
            }
        }
    }

    /** Waits until the state loop's state holds still for 150 ms and the EDT has run what it was given. */
    private static void settle(final Window w) {
        final AtomicReference<AppState> last = new AtomicReference<>(w.loop().state());
        Awaitility.await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50))
                .pollDelay(Duration.ofMillis(150))
                .until(() -> {
                    SwingUtilities.invokeAndWait(() -> { });
                    return last.getAndSet(w.loop().state()) == w.loop().state();
                });
    }

    /** {@code value} on the EDT once it is neither null nor false, within {@code millis}. */
    private static <T> T await(final String what, final Supplier<T> value, final long millis) {
        return Awaitility.await(what).atMost(Duration.ofMillis(millis)).pollInterval(Duration.ofMillis(50))
                .until(() -> onEdt(value::get), v -> v != null && !(v instanceof Boolean b && !b));
    }

    private static void await(final String what, final BooleanSupplier condition, final long millis) {
        await(what, () -> condition.getAsBoolean() ? Boolean.TRUE : null, millis);
    }

    private static <T> T onEdt(final Supplier<T> s) throws Exception {
        final AtomicReference<T> r = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> r.set(s.get()));
        return r.get();
    }

    private static <T> T onEdtUnchecked(final Supplier<T> s) {
        try {
            return SwingUtilities.isEventDispatchThread() ? s.get() : onEdt(s);
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The tooltip shown when the pointer rests on {@code b}, as the tooltip manager shows it, or "" when none shows: in
     * every window, since the off-screen window never has the desktop's focus.
     */
    private static String hoverTip(final AbstractButton b) throws Exception {
        final Object mode = UIManager.get("ToolTipManager.enableToolTipMode");
        final int delayMillis = ToolTipManager.sharedInstance().getInitialDelay();
        try {
            onEdt(() -> {
                UIManager.put("ToolTipManager.enableToolTipMode", "allWindows");
                ToolTipManager.sharedInstance().setInitialDelay(0);
                final long t = System.currentTimeMillis();
                b.dispatchEvent(new MouseEvent(b, MouseEvent.MOUSE_ENTERED, t, 0, 5, 5, 0, false));
                b.dispatchEvent(new MouseEvent(b, MouseEvent.MOUSE_MOVED, t, 0, 6, 6, 0, false));
                return null;
            });
            final AtomicReference<String> shown = new AtomicReference<>("");
            try {
                Awaitility.await("the tooltip").atMost(Duration.ofSeconds(2)).until(() -> {
                    shown.set(onEdt(() -> Stream.of(java.awt.Window.getWindows())
                            .map(w -> find(w, JToolTip.class, Component::isShowing))
                            .flatMap(Optional::stream).map(JToolTip::getTipText).findFirst().orElse("")));
                    return !shown.get().isEmpty();
                });
            } catch (final ConditionTimeoutException _) {
                // none shows: the caller's assertion says so
            }
            return shown.get();
        } finally {
            onEdt(() -> {
                b.dispatchEvent(new MouseEvent(b, MouseEvent.MOUSE_EXITED, System.currentTimeMillis(), 0, -1, -1, 0,
                        false));
                UIManager.put("ToolTipManager.enableToolTipMode", mode);
                ToolTipManager.sharedInstance().setInitialDelay(delayMillis);
                return null;
            });
        }
    }

    private Window open(final String keys) throws Exception {
        return open(keys, null);
    }

    /** A window whose embedded server is {@code server}, or none when null. */
    private Window open(final String keys, final ServerToggle server) throws Exception {
        return open(keys, server, TopicPort.NONE);
    }

    /** A window whose tabs' topics {@code topics} reads. */
    private Window open(final String keys, final ServerToggle server, final TopicPort topics) throws Exception {
        System.setProperty(Platform.KEYS_PROPERTY, keys);
        System.setProperty("comando.prefsNode", PREFS);
        final IntentLog.Replay replay =
                IntentLog.read(Path.of(getClass().getResource("/replay/snapshot.jsonl").toURI()));
        final RecordingPorts ports = new RecordingPorts();
        final Deferred effects = new Deferred();
        final StateLoop loop = replay.loop(Clock.SYSTEM, effects);
        final List<Intent> sent = new CopyOnWriteArrayList<>();
        final IntentSink recording = i -> {
            sent.add(i);
            loop.dispatch(i);
        };
        final TranscriptRegistry transcripts = new TranscriptRegistry();
        final ComandoUi ui = new ComandoUi(new ComandoUi.Dependencies(recording, loop::state, loop, transcripts,
                new ResultRegistry(),
                new ConsoleRegistry(), new SchemaRegistry(), new Texts(), List::of, server, Setup.NONE,
                "keys", windowHome, null, () -> { }));
        effects.target = new EffectRouter(ports, ports, ports, ui, ports, ports);
        open.add(() -> {
            ui.close();
            loop.close();
        });
        final List<Frame> before = List.of(Frame.getFrames());
        loop.start();
        ui.topics(topics);
        ui.start();
        // the frame this start opened; an earlier test's may not be gone yet
        final JFrame frame = onEdt(() -> (JFrame) Stream.of(Frame.getFrames())
                .filter(f -> f instanceof JFrame && f.isShowing() && !before.contains(f)).findFirst().orElseThrow());
        return new Window(loop, ui, sent, frame, transcripts);
    }

    private static final class Texts implements PanelTexts {
        private final Map<String, String> map = new ConcurrentHashMap<>();

        @Override
        public String load(final PanelId panel) {
            return map.getOrDefault(panel.value(), "");
        }

        @Override
        public void changed(final PanelId panel, final String text) {
            map.put(panel.value(), text);
        }

        @Override
        public void forget(final PanelId panel) {
            map.remove(panel.value());
        }
    }

    /** Effects go to the router once the shell exists, as in the app. */
    private static final class Deferred implements StateLoop.EffectHandler {
        /** Written by the test's thread once the shell exists; read by the loop's thread. */
        volatile StateLoop.EffectHandler target;

        @Override
        public void handle(final Effect effect) {
            if (target != null) {
                target.handle(effect);
            }
        }
    }

    /** A started window with one panel, and the intents it sent. */
    private record Window(StateLoop loop, ComandoUi ui, List<Intent> intents, JFrame frame,
            TranscriptRegistry transcripts) implements AutoCloseable {
        @Override
        public void close() {
            ui.close();
            loop.close();
        }
    }
}
