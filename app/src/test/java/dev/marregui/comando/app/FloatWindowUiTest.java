package dev.marregui.comando.app;

import java.awt.Component;
import java.awt.DefaultKeyboardFocusManager;
import java.awt.Frame;
import java.awt.KeyboardFocusManager;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.event.WindowEvent;
import java.awt.geom.Rectangle2D;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.AbstractButton;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.JTabbedPane;
import javax.swing.MenuElement;
import javax.swing.MenuSelectionManager;
import javax.swing.Popup;
import javax.swing.PopupFactory;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;
import javax.swing.text.JTextComponent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.port.TerminalPort;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.testkit.FakeClaude;
import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.panels.editor.EditorPanel;
import dev.marregui.comando.ui.widgets.transcript.render.TranscriptCanvas;

import static dev.marregui.comando.testkit.Await.until;
import static dev.marregui.comando.testkit.Swing.await;
import static dev.marregui.comando.testkit.Swing.find;
import static dev.marregui.comando.testkit.Swing.onEdt;
import static org.assertj.core.api.Assertions.assertThat;

/// Panels floating in windows of their own, beside comando's main window. Opens the windows, so this runs in
/// `./gradlew :app:uiTest`; they are off screen.
/// - a panel floated and returned by its tab's menu keeps its editor and the text in it
/// - a shell running in a panel is the same shell after the panel floated and returned
/// - a link followed in a floating document opens a tab in that document's window
/// - a file already open comes forward in the window that has it
/// - a floating window closes with its last tab
/// - a floating window closed by the user closes its panels and leaves their sessions
/// - the main window's Session tab keeps its own session while a floating window has the keyboard
/// - a session streaming in a floating window updates there while the main window's panel has the focus
/// - the last panel of the main tabs neither floats nor closes
/// - quitting closes every floating window
/// - a tab that leaves a window or moves in it, and a window that closes, leave the other tabs in front as they were
/// - a link's file opens in its window without passing through the main tabs, or takes the user to the main window
/// - the window the user is in keeps the focus, its right side too, and typing in it holds off a session's
/// - a view asked for in a floating window takes the user to the main one
/// - a window closed while a link's file is read, and a shell the user stopped, stay so
/// - wrap-ups end wherever their panels are by then; questions about programs outlive their window
@EnabledIfSystemProperty(named = "comando.uiTests", matches = "true")
class FloatWindowUiTest {

    /// The names of a floating window, of its tabs, of the main tabs, and of the lower panel's tabs in either window.
    private static final String FLOAT = "float";
    private static final String FLOAT_TABS = "float-tabs";
    private static final String MAIN_TABS = "workspace";
    private static final String LOWER_TABS = "lower";

    /// The window comando takes for the active one, none at first: off screen no window ever is on macOS, and a virtual
    /// display without a window manager leaves the last one opened active for good.
    private final AtomicReference<Window> active = new AtomicReference<>();

    @TempDir
    Path home;

    private PopupFactory popups;
    private KeyboardFocusManager keyboard;

    /// Tab menus are laid out but never shown, so no popup reaches the desktop; the test says which window is active.
    @BeforeEach
    void noPopupAndNoActiveWindow() {
        popups = PopupFactory.getSharedInstance();
        keyboard = KeyboardFocusManager.getCurrentKeyboardFocusManager();
        PopupFactory.setSharedInstance(new PopupFactory() {
            @Override
            public Popup getPopup(final Component owner, final Component contents, final int x, final int y) {
                return new Popup() {
                };
            }
        });
        KeyboardFocusManager.setCurrentKeyboardFocusManager(new DefaultKeyboardFocusManager() {
            @Override
            public Window getActiveWindow() {
                return active.get();
            }
        });
    }

    /// The popups and the keyboard as the next test expects them.
    @AfterEach
    void popupsAsBefore() throws Exception {
        PopupFactory.setSharedInstance(popups);
        KeyboardFocusManager.setCurrentKeyboardFocusManager(keyboard);
        onEdt(() -> {
            MenuSelectionManager.defaultManager().clearSelectedPath();
            return null;
        });
    }

    /// "Float in a new window" on a panel's tab moves it out of the main tabs, "Return to main window" on its floating
    /// tab moves it back and closes the window; the editor is the same component throughout, with its text and caret.
    @Test
    void floatAndReturnKeepTheEditorAndItsText() throws Exception {
        try (final App app = start(() -> { })) {
            final PanelId notes = addPanel(app, "notes");
            final JTabbedPane main = mainTabs();
            final JTextComponent area = onEdt(() -> panelIn(main, notes).editor().area());
            onEdt(() -> {
                area.setText("select 41 + 1");
                area.setCaretPosition(6);
                return null;
            });

            rightClickTab(main, notes);
            clickItem("Float in a new window");
            final JTabbedPane tabs = strip(floatOf(notes), FLOAT_TABS);
            assertThat(onEdt(() -> indexOf(main, notes))).as("no longer in the main tabs").isNegative();
            assertEditor(tabs, notes, area);

            rightClickTab(tabs, notes);
            clickItem("Return to main window");
            until("back in the main tabs, its window closed",
                    () -> onEdt(() -> indexOf(main, notes) >= 0 && floats().isEmpty()));
            assertEditor(main, notes, area);
        }
    }

    /// A shell started in the main window answers with a variable set before the moves, under the same process id, both
    /// in the floating window and back in the main one.
    @Test
    void aRunningShellSurvivesFloatAndReturn() throws Exception {
        try (final App app = start(() -> { })) {
            final PanelId notes = addPanel(app, "notes");
            final TerminalPort terminals = app.ui().terminals();
            assertThat(terminals.start(notes, Optional.of(home))).doesNotStartWith("refused");
            until("the shell runs", () -> terminal(terminals, notes).running());
            final long pid = terminal(terminals, notes).pid();
            type(terminals, notes, "kept=41");

            app.loop().dispatch(new Intent.FloatPanel(notes, newWindow()));
            floatOf(notes);
            assertAnswers(terminals, notes, "floating");
            assertThat(terminal(terminals, notes).pid()).as("the same shell, floating").isEqualTo(pid);

            app.loop().dispatch(new Intent.PlacePanel(notes, false));
            until("back in the main tabs", () -> onEdt(() -> holds(mainFrame(), MAIN_TABS, notes)));
            assertAnswers(terminals, notes, "returned");
            assertThat(terminal(terminals, notes).pid()).as("the same shell, returned").isEqualTo(pid);
        }
    }

    /// A double click on a link of a floating page opens the file in a new tab in front in the page's window, and not
    /// in the main tabs.
    @Test
    void aLinkInAFloatingDocumentOpensATabInItsWindow() throws Exception {
        final Path page = Files.writeString(home.resolve("page.md"), "Read [the notes](notes.txt) today.\n");
        Files.writeString(home.resolve("notes.txt"), "notes\n");
        try (final App app = start(() -> { })) {
            final PanelId doc = open(app, page);
            app.loop().dispatch(new Intent.FloatPanel(doc, newWindow()));
            final Frame window = floatOf(doc);
            final int inMain = onEdt(mainTabs()::getTabCount);

            followLink(window, "the notes");

            final PanelId notes = await("the linked file's panel", () -> titled(app, "notes.txt"));
            until("the linked file in front in the page's window",
                    () -> onEdt(() -> inFront(window, FLOAT_TABS, notes)));
            assertThat(onEdt(() -> holds(window, FLOAT_TABS, doc))).as("the page keeps its tab").isTrue();
            assertThat(onEdt(mainTabs()::getTabCount)).as("the main tabs unchanged").isEqualTo(inMain);
            assertThat(onEdt(() -> floats().size())).as("no other window").isEqualTo(1);
        }
    }

    /// Links of a floating page to files already open bring each forward where it is: one in the main tabs, one behind
    /// the page in its own window. No panel is added and none changes window.
    @Test
    void aFileAlreadyOpenComesForwardWhereItIs() throws Exception {
        final Path page = Files.writeString(home.resolve("page.md"),
                "Read [the notes](notes.txt), [the plan](plan.txt).\n");
        final Path notesFile = Files.writeString(home.resolve("notes.txt"), "notes\n");
        final Path planFile = Files.writeString(home.resolve("plan.txt"), "plan\n");
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId plan = open(app, planFile);
            final PanelId notes = open(app, notesFile);
            final PanelId doc = open(app, page);
            final PanelId other = addPanel(app, "other");
            final String id = newWindow();
            loop.dispatch(new Intent.FloatPanel(notes, id));
            loop.dispatch(new Intent.FloatPanel(doc, id));
            final Frame window = floatOf(doc);
            loop.dispatch(new Intent.FocusPanel(other));
            until("the page in front of the notes, the plan behind another panel",
                    () -> onEdt(() -> inFront(window, FLOAT_TABS, doc) && holds(window, FLOAT_TABS, notes)
                            && inFront(mainFrame(), MAIN_TABS, other)));
            final int panels = loop.state().panels().size();

            followLink(window, "the plan");
            until("the plan in front in the main tabs", () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, plan)));
            assertThat(onEdt(() -> holds(window, FLOAT_TABS, plan))).as("the plan stays in the main window").isFalse();

            followLink(window, "the notes");
            until("the notes in front in their window", () -> onEdt(() -> inFront(window, FLOAT_TABS, notes)));
            assertThat(onEdt(() -> holds(mainFrame(), MAIN_TABS, notes))).as("the notes stay there").isFalse();
            assertThat(loop.state().panels()).as("no panel added").hasSize(panels);
        }
    }

    /// Of two tabs in a floating window, closing the first leaves the window with the second; closing that one, by its
    /// tab's menu, closes the window.
    @Test
    void theLastTabClosesTheWindow() throws Exception {
        try (final App app = start(() -> { })) {
            final PanelId first = addPanel(app, "first");
            final PanelId last = addPanel(app, "last");
            final String id = newWindow();
            app.loop().dispatch(new Intent.FloatPanel(first, id));
            app.loop().dispatch(new Intent.FloatPanel(last, id));
            final Frame window = floatOf(last);
            until("both tabs in one window", () -> onEdt(() -> holds(window, FLOAT_TABS, first)));

            app.loop().dispatch(new Intent.ClosePanel(first));
            until("the first tab gone", () -> onEdt(() -> !holds(window, FLOAT_TABS, first)));
            assertThat(onEdt(window::isShowing)).as("the window stays for its other tab").isTrue();

            rightClickTab(strip(window, FLOAT_TABS), last);
            clickItem("Close");
            until("the window closed", () -> onEdt(() -> floats().isEmpty()));
            assertThat(app.loop().state().panel(last)).as("its panel closed").isEmpty();
        }
    }

    /// The user closes a floating window that holds a session's panel and another: both close, the session stays,
    /// comando does not quit, and the session opened again shows in the main window.
    @Test
    void closingTheWindowClosesItsPanelsAndLeavesTheSession() throws Exception {
        final AtomicInteger quits = new AtomicInteger();
        try (final App app = start(quits::incrementAndGet)) {
            final StateLoop loop = app.loop();
            // the first session takes the panel comando starts with: another one stays in the main tabs
            final PanelId reviews = addSession(app, "reviews");
            addPanel(app, "stays");
            final PanelId notes = addPanel(app, "notes");
            final String id = newWindow();
            loop.dispatch(new Intent.FloatPanel(reviews, id));
            loop.dispatch(new Intent.FloatPanel(notes, id));
            final Frame window = floatOf(notes);
            until("both tabs in one window", () -> onEdt(() -> holds(window, FLOAT_TABS, reviews)));

            close(window);
            until("the window closed, its panels too", () -> onEdt(() -> floats().isEmpty())
                    && loop.state().panel(reviews).isEmpty() && loop.state().panel(notes).isEmpty());
            assertThat(loop.state().session("reviews")).as("the session carries on").isPresent();

            // its panel shows in the main window after the close: by then a quit would have been asked for
            loop.dispatch(new Intent.OpenSession("reviews", loop.state().focused(), PanelId.random()));
            final PanelId again = await("the session's panel again", () -> panelOf(app, "reviews"));
            until("it shows in the main window", () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, again)));
            assertThat(quits).as("comando does not quit").hasValue(0);
        }
    }

    /// With the keyboard in a floating session's editor, the main window's Session tab shows the session of its own
    /// front tab, and what that session writes meanwhile; the floating window shows its own.
    @Test
    void theMainWindowsSessionTabKeepsItsSessionWhileAFloatHasTheFocus() throws Exception {
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId reviews = addSession(app, "reviews");
            final PanelId builds = addSession(app, "builds");
            say(app, "reviews", "m1", "the review is read");
            say(app, "builds", "m1", "the build is green");
            loop.dispatch(new Intent.FocusPanel(builds));
            loop.dispatch(new Intent.SelectLowerTab(LowerTab.SESSION));
            until("the main window shows its session",
                    () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, builds)
                            && says(mainFrame(), "the build is green")));

            loop.dispatch(new Intent.FloatPanel(reviews, newWindow()));
            final Frame window = floatOf(reviews);
            final JTabbedPane tabs = strip(window, FLOAT_TABS);
            until("the keyboard in the floating editor", () -> onEdt(() -> {
                final Component area = panelIn(tabs, reviews).editor().area();
                area.requestFocusInWindow();
                return window.getMostRecentFocusOwner() == area && loop.state().focused().equals(reviews);
            }));
            until("the floating window shows its session", () -> onEdt(() -> says(window, "the review is read")));

            // written after the focus moved: once it shows, the main window has rendered for the floating panel's focus
            say(app, "builds", "m2", "the tests are green");
            until("the main window's session goes on there",
                    () -> onEdt(() -> says(mainFrame(), "the tests are green")));
            assertThat(onEdt(() -> says(mainFrame(), "the review is read"))).as("not the floating session").isFalse();
            assertThat(onEdt(() -> says(window, "the build is green"))).as("nor the main one floating").isFalse();
            assertThat(onEdt(() -> inFront(mainFrame(), MAIN_TABS, builds))).as("its tab still in front").isTrue();
            assertThat(loop.state().focused()).as("the focus still in the floating window").isEqualTo(reviews);
        }
    }

    /// What a floating session writes shows in its window as it comes, with the focus on a panel of the main window.
    @Test
    void aSessionStreamingInAFloatUpdatesThere() throws Exception {
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId notes = addPanel(app, "notes");
            final PanelId reviews = addSession(app, "reviews");
            loop.dispatch(new Intent.FloatPanel(reviews, newWindow()));
            final Frame window = floatOf(reviews);
            say(app, "reviews", "m1", "reading the change");
            until("the first words", () -> onEdt(() -> says(window, "reading the change")));

            loop.dispatch(new Intent.FocusPanel(notes));
            until("the focus in the main window", () -> loop.state().focused().equals(notes)
                    && onEdt(() -> inFront(mainFrame(), MAIN_TABS, notes)));
            say(app, "reviews", "m2", "two findings so far");
            until("the next words", () -> onEdt(() -> says(window, "two findings so far")));
            assertThat(onEdt(() -> says(window, "reading the change"))).as("after the first ones").isTrue();
        }
    }

    /// With every other panel floating, the last one of the main tabs is refused a window and a close, each with a
    /// notice, and stays where it is.
    @Test
    void theLastMainTabNeitherFloatsNorCloses() throws Exception {
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId last = loop.state().focused();
            final PanelId notes = addPanel(app, "notes");
            loop.dispatch(new Intent.FloatPanel(notes, newWindow()));
            floatOf(notes);
            until("one main tab left", () -> onEdt(() -> mainTabsNow().getTabCount() == 1));

            loop.dispatch(new Intent.FloatPanel(last, newWindow()));
            until("the refusal to float", () -> warned(app, "The last panel of the main tabs cannot float"));
            loop.dispatch(new Intent.ClosePanel(last));
            until("the refusal to close", () -> warned(app, "The last panel of the main tabs cannot be closed"));

            // a tab added after both refusals: once it shows, the window has rendered what they left
            final PanelId later = addPanel(app, "later");
            assertThat(onEdt(() -> holds(mainFrame(), MAIN_TABS, last))).as("still in the main tabs").isTrue();
            assertThat(onEdt(() -> holds(mainFrame(), MAIN_TABS, later))).isTrue();
            assertThat(onEdt(() -> floats().size())).as("no second window").isEqualTo(1);
        }
    }

    /// The main window closed by the user quits comando, once, and both floating windows go with it.
    @Test
    void quitClosesEveryFloat() throws Exception {
        final AtomicInteger quits = new AtomicInteger();
        final Frame one;
        final Frame two;
        try (final App app = start(quits::incrementAndGet)) {
            final PanelId first = addPanel(app, "first");
            final PanelId second = addPanel(app, "second");
            app.loop().dispatch(new Intent.FloatPanel(first, newWindow()));
            app.loop().dispatch(new Intent.FloatPanel(second, newWindow()));
            one = floatOf(first);
            two = floatOf(second);
            assertThat(one).as("a window each").isNotSameAs(two);

            close(onEdt(FloatWindowUiTest::mainFrame));
            until("comando quits", () -> quits.get() > 0);
        }
        // the application has closed now, as it does when its window asks to quit
        until("no window left", () -> onEdt(() -> floats().isEmpty() && mainFrame() == null));
        assertThat(onEdt(() -> one.isDisplayable() || two.isDisplayable())).as("both disposed").isFalse();
        assertThat(quits).hasValue(1);
    }

    /// A background tab leaves its window's own front tab in front: floated from the main tabs, returned from a
    /// floating window, and sent to the right side.
    @Test
    void aBackgroundTabLeavesTheFrontTabItLeavesBehind() throws Exception {
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId x = addPanel(app, "x");
            final PanelId front = addPanel(app, "front");
            addPanel(app, "last");
            loop.dispatch(new Intent.FocusPanel(front));
            until("the front tab", () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, front)));
            final String id = newWindow();
            loop.dispatch(new Intent.FloatPanel(x, id));
            final Frame window = floatOf(x);
            assertThat(onEdt(() -> inFront(mainFrame(), MAIN_TABS, front))).as("after a float").isTrue();

            final PanelId a = addPanel(app, "a");
            final PanelId b = addPanel(app, "b");
            loop.dispatch(new Intent.FloatPanel(a, id));
            loop.dispatch(new Intent.FloatPanel(b, id));
            loop.dispatch(new Intent.FocusPanel(a));
            until("a in front of its window", () -> onEdt(() -> inFront(window, FLOAT_TABS, a)
                    && holds(window, FLOAT_TABS, b)));
            loop.dispatch(new Intent.PlacePanel(x, false));
            until("x returned", () -> onEdt(() -> holds(mainFrame(), MAIN_TABS, x)));
            assertThat(onEdt(() -> inFront(window, FLOAT_TABS, a))).as("after a return").isTrue();

            loop.dispatch(new Intent.FocusPanel(front));
            until("the front tab again", () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, front)));
            loop.dispatch(new Intent.PlacePanel(x, true));
            until("x at the right side", () -> onEdt(() -> !holds(mainFrame(), MAIN_TABS, x)));
            assertThat(onEdt(() -> inFront(mainFrame(), MAIN_TABS, front))).as("after a move to the side").isTrue();
        }
    }

    /// A floating window closed after another had the focus leaves the main window's own front tab in front, not the
    /// tab nearest in the panels' order.
    @Test
    void aClosedWindowLeavesTheMainFrontTab() throws Exception {
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId front = addPanel(app, "front");
            addPanel(app, "b");
            final PanelId one = addPanel(app, "one");
            final PanelId two = addPanel(app, "two");
            addPanel(app, "c");
            loop.dispatch(new Intent.FloatPanel(one, newWindow()));
            loop.dispatch(new Intent.FloatPanel(two, newWindow()));
            floatOf(one);
            final Frame window = floatOf(two);
            loop.dispatch(new Intent.FocusPanel(front));
            until("the front tab", () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, front)));
            loop.dispatch(new Intent.FocusPanel(two));
            until("the second window focused", () -> loop.state().focused().equals(two));

            close(window);
            until("the focus on the front tab", () -> loop.state().panel(two).isEmpty()
                    && loop.state().focused().equals(front));
            until("still in front", () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, front)));
        }
    }

    /// An agent that focuses its panel in another window does not take the focus from the window the user is in, so the
    /// commands go on meaning what the user sees.
    @Test
    void theUsersWindowKeepsTheFocus() throws Exception {
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId reviews = addSession(app, "reviews");
            final PanelId builds = addSession(app, "builds");
            loop.dispatch(new Intent.FloatPanel(reviews, newWindow()));
            final Frame window = floatOf(reviews);
            loop.dispatch(new Intent.FocusPanel(builds));
            until("the main window's session", () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, builds)));

            active.set(onEdt(FloatWindowUiTest::mainFrame));
            loop.dispatch(new Intent.FocusPanel(reviews));
            loop.dispatch(new Intent.Notify(Notice.Level.WARN, "asked", false));
            until("the focus back in the main window", () -> warned(app, "asked")
                    && loop.state().focused().equals(builds));

            active.set(window);
            loop.dispatch(new Intent.FocusPanel(builds));
            loop.dispatch(new Intent.Notify(Notice.Level.WARN, "asked again", false));
            until("the focus back in the floating window", () -> warned(app, "asked again")
                    && loop.state().focused().equals(reviews));
        }
    }

    /// A panel of the right side the user is in gets the focus back, not the main tab in front beside it.
    @Test
    void theRightSideKeepsTheFocus() throws Exception {
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId reviews = addSession(app, "reviews");
            addPanel(app, "front");
            final PanelId beside = addSession(app, "beside");
            loop.dispatch(new Intent.FloatPanel(reviews, newWindow()));
            floatOf(reviews);
            active.set(onEdt(FloatWindowUiTest::mainFrame));
            loop.dispatch(new Intent.PlacePanel(beside, true));
            until("on the right side", () -> onEdt(() -> !holds(mainFrame(), MAIN_TABS, beside)));
            // the window has rendered the focus there once the event thread is free again
            onEdt(() -> null);

            loop.dispatch(new Intent.FocusPanel(reviews));
            loop.dispatch(new Intent.Notify(Notice.Level.WARN, "asked", false));
            until("the focus back in a panel of the main window", () -> warned(app, "asked")
                    && !loop.state().focused().equals(reviews));
            assertThat(loop.state().focused()).isEqualTo(beside);
        }
    }

    /// A key typed in a floating window counts as the user's typing: a session's wish to have its panel in front waits
    /// for the pause, as it does in the main window.
    @Test
    void aSessionsFocusWaitsWhileTheUserTypesInAFloat() throws Exception {
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId reviews = addSession(app, "reviews");
            addPanel(app, "stays");
            final PanelId notes = addPanel(app, "notes");
            final String id = newWindow();
            loop.dispatch(new Intent.FloatPanel(reviews, id));
            loop.dispatch(new Intent.FloatPanel(notes, id));
            final JTabbedPane tabs = strip(floatOf(notes), FLOAT_TABS);
            until("the notes focused", () -> loop.state().focused().equals(notes));
            final long typed = System.nanoTime();
            press(onEdt(() -> panelIn(tabs, notes).editor().area()), 0, KeyEvent.VK_A);
            loop.dispatch(new Intent.SessionLayout("reviews", reviews, null, null));
            until("the session's panel in front", () -> loop.state().focused().equals(reviews));
            // the pause is two seconds; without it the panel comes within a render or two
            assertThat(Duration.ofNanos(System.nanoTime() - typed)).as("after the pause")
                    .isGreaterThan(Duration.ofMillis(1_900));
        }
    }

    /// The Changes view asked for by its key in a floating window, which shows no view, moves the focus to the main
    /// window, where it shows.
    @Test
    void aViewAskedForInAFloatTakesTheUserToTheMainWindow() throws Exception {
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId notes = addPanel(app, "notes");
            final PanelId stays = addPanel(app, "stays");
            loop.dispatch(new Intent.FloatPanel(notes, newWindow()));
            final JTabbedPane tabs = strip(floatOf(notes), FLOAT_TABS);
            until("the main window's front", () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, stays)));
            press(onEdt(() -> panelIn(tabs, notes).editor().area()),
                    onEdt(() -> Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx()), KeyEvent.VK_K);
            until("the view, with the focus in the main window", () -> !loop.state().views().isEmpty()
                    && loop.state().focused().equals(stays));
        }
    }

    /// The file of a link followed in a floating page is never a main tab on its way to that window, and one that no
    /// panel shows takes the user to the main window, where it does show.
    @Test
    void aFloatingPagesLinksLeaveTheMainTabsAsTheyWere() throws Exception {
        final Path page = Files.writeString(home.resolve("page.md"),
                "Read [the notes](notes.txt) and [the data](data.bin) today.\n");
        Files.writeString(home.resolve("notes.txt"), "notes\n");
        Files.write(home.resolve("data.bin"), new byte[] {0, 1, 2, 0, 3});
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId front = addPanel(app, "front");
            addPanel(app, "stays");
            final PanelId doc = open(app, page);
            loop.dispatch(new Intent.FloatPanel(doc, newWindow()));
            final Frame window = floatOf(doc);
            loop.dispatch(new Intent.FocusPanel(front));
            until("the main window's front", () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, front)));
            loop.dispatch(new Intent.FocusPanel(doc));
            until("the page focused", () -> loop.state().focused().equals(doc));
            final AtomicInteger changes = new AtomicInteger();
            onEdt(() -> {
                mainTabsNow().addChangeListener(_ -> changes.incrementAndGet());
                return null;
            });
            followLink(window, "the notes");
            final PanelId notes = await("the linked file's panel", () -> titled(app, "notes.txt"));
            until("in the page's window", () -> onEdt(() -> inFront(window, FLOAT_TABS, notes)));
            assertThat(changes).as("changes of the main window's front").hasValue(0);

            loop.dispatch(new Intent.FocusPanel(doc));
            until("the page in front again", () -> onEdt(() -> inFront(window, FLOAT_TABS, doc)));
            followLink(window, "the data");
            until("the file's view, with the focus in the main window", () -> !loop.state().views().isEmpty()
                    && loop.state().focused().equals(front));
        }
    }

    /// A background tab moved among the main tabs leaves the one in front there, the focus in a floating window.
    @Test
    void aTabMovedInItsStripLeavesTheFrontTab() throws Exception {
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId floating = addPanel(app, "floating");
            final PanelId moved = addPanel(app, "moved");
            final PanelId front = addPanel(app, "front");
            final PanelId stays = addPanel(app, "stays");
            loop.dispatch(new Intent.FloatPanel(floating, newWindow()));
            floatOf(floating);
            loop.dispatch(new Intent.FocusPanel(front));
            until("the main window's front", () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, front)));
            loop.dispatch(new Intent.FocusPanel(floating));
            until("the floating panel focused", () -> loop.state().focused().equals(floating));

            loop.dispatch(new Intent.MovePanel(moved, loop.state().panels().size()));
            until("moved behind the others", () -> onEdt(() -> indexOf(mainTabsNow(), moved)
                    > indexOf(mainTabsNow(), stays)));
            assertThat(onEdt(() -> inFront(mainFrame(), MAIN_TABS, front))).as("still in front").isTrue();
        }
    }

    /// A window closed while the file of a link followed in it is read stays closed: the file opens in the main tabs.
    @Test
    void aWindowClosedDuringALinksReadStaysClosed() throws Exception {
        final Path page = Files.writeString(home.resolve("page.md"), "Read [the notes](notes.txt) today.\n");
        Files.writeString(home.resolve("notes.txt"), "notes\n");
        try (final App app = start(() -> { })) {
            final PanelId doc = open(app, page);
            app.loop().dispatch(new Intent.FloatPanel(doc, newWindow()));
            // the close is through before the event thread can take the file read
            followLink(floatOf(doc), "the notes", () -> {
                app.loop().dispatch(new Intent.ClosePanel(doc));
                until("the page closed", () -> app.loop().state().panel(doc).isEmpty());
            });
            final PanelId notes = await("the linked file's panel", () -> titled(app, "notes.txt"));
            until("in the main tabs, no window left", () -> onEdt(() -> holds(mainFrame(), MAIN_TABS, notes)
                    && floats().isEmpty()));
        }
    }

    /// A shell the user stopped stays stopped when its panel floats with the Terminal tab in front.
    @Test
    void aStoppedShellStaysStoppedInAFloat() throws Exception {
        try (final App app = start(() -> { })) {
            final PanelId notes = addPanel(app, "notes");
            app.loop().dispatch(new Intent.SelectLowerTab(LowerTab.TERMINAL));
            final TerminalPort terminals = app.ui().terminals();
            until("the shell runs", () -> terminal(terminals, notes).running());
            assertThat(terminals.stop(notes)).doesNotStartWith("refused");
            until("the shell stopped", () -> !terminal(terminals, notes).running());
            app.loop().dispatch(new Intent.FloatPanel(notes, newWindow()));
            final Frame window = floatOf(notes);
            // the window's title is set after its lower panel is drawn, which is what would start a shell
            until("the window drawn", () -> onEdt(() -> window.getTitle().contains("notes")));
            assertThat(terminal(terminals, notes).running()).as("started again").isFalse();
        }
    }

    /// Two wrap-ups under way both end, one begun in a floating window whose panel returned meanwhile: each session
    /// stops and its panel closes.
    @Test
    void wrapUpsEndWhereverTheirPanelsAre() throws Exception {
        final Path go = home.resolve("clear.go");
        final Path claude = FakeClaude.at(home.resolve("fake-claude.sh"))
                .onPrompt("/clear", FakeClaude.waitFor(go), FakeClaude.init("fake-2"), FakeClaude.result("done"))
                .onAnyPrompt(FakeClaude.init("fake-1"), FakeClaude.text("m1", "done"), FakeClaude.result("done"))
                .write();
        try (final App app = start(claude, () -> { })) {
            final StateLoop loop = app.loop();
            addPanel(app, "stays");
            for (final String name : List.of("one", "two")) {
                final PanelId panel = addSession(app, name);
                loop.dispatch(new Intent.StartSession(name));
                until(name + " open", () -> session(app, name).status() == Status.OPEN);
                loop.dispatch(new Intent.RunText(panel, "hello", Target.CLAUDE));
                until("the first turn of " + name, () -> !session(app, name).isBusy()
                        && session(app, name).spec().claudeSessionId().equals("fake-1"));
            }
            final PanelId one = panelOf(app, "one");
            loop.dispatch(new Intent.FloatPanel(one, newWindow()));
            wrapUp(floatOf(one));
            until("one clearing", () -> session(app, "one").isBusy());
            loop.dispatch(new Intent.PlacePanel(one, false));
            until("one returned", () -> onEdt(() -> holds(mainFrame(), MAIN_TABS, one) && floats().isEmpty()));
            loop.dispatch(new Intent.FocusPanel(panelOf(app, "two")));
            until("two in front", () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, panelOf(app, "two"))));
            wrapUp(onEdt(FloatWindowUiTest::mainFrame));
            until("two clearing", () -> session(app, "two").isBusy());

            Files.writeString(go, "");
            until("both stopped, their panels closed", () -> List.of("one", "two").stream()
                    .allMatch(n -> session(app, n).status() == Status.CLOSED && panelOf(app, n) == null));
        }
    }

    /// A window whose shell runs a program asks before it closes: Cancel keeps it, its shell running; and the question
    /// a quit asks stays when the floating window with the focus closes behind it.
    @Test
    void questionsNameTheProgramAndOutliveTheirWindow() throws Exception {
        try (final App app = start(() -> { })) {
            final StateLoop loop = app.loop();
            final PanelId job = addPanel(app, "job");
            final TerminalPort terminals = app.ui().terminals();
            assertThat(terminals.start(job, Optional.of(home))).doesNotStartWith("refused");
            type(terminals, job, "sleep 300");
            until("the program runs", () -> terminal(terminals, job).job() != null
                    && terminal(terminals, job).job().contains("sleep"));
            loop.dispatch(new Intent.FloatPanel(job, newWindow()));
            final Frame window = floatOf(job);
            close(window);
            answer("Cancel");
            assertThat(terminal(terminals, job).running()).as("the shell after Cancel").isTrue();
            assertThat(onEdt(window::isShowing)).as("the window after Cancel").isTrue();

            final PanelId notes = addPanel(app, "notes");
            loop.dispatch(new Intent.FloatPanel(notes, newWindow()));
            floatOf(notes);
            close(onEdt(FloatWindowUiTest::mainFrame));
            await("the quit's question", FloatWindowUiTest::question);
            loop.dispatch(new Intent.ClosePanel(notes));
            until("the window closed behind it", () -> onEdt(() -> floats().size() == 1));
            assertThat(onEdt(() -> question() != null)).as("the question stays").isTrue();
            answer("Cancel");
        }
    }

    // ---- windows and tabs; what takes or returns a component without waiting is called on the EDT

    /// comando's main window; null while there is none.
    private static JFrame mainFrame() {
        for (final Frame f : Frame.getFrames()) {
            if (f instanceof final JFrame j && f.isDisplayable() && f.getTitle().startsWith("comando")
                    && !FLOAT.equals(f.getName())) {
                return j;
            }
        }
        return null;
    }

    /// The floating windows open now.
    private static List<Frame> floats() {
        return Arrays.stream(Frame.getFrames()).filter(f -> f.isDisplayable() && FLOAT.equals(f.getName())).toList();
    }

    /// Awaits the floating window that shows the panel `id` in one of its tabs.
    private static Frame floatOf(final PanelId id) {
        return await("the floating window of panel " + id.value(), () -> floats().stream()
                .filter(f -> f.isShowing() && holds(f, FLOAT_TABS, id)).findFirst().orElse(null));
    }

    /// Awaits the tabs named `name` in `window`.
    private static JTabbedPane strip(final Frame window, final String name) {
        return await("the " + name + " tabs", () -> stripNow(window, name));
    }

    private static JTabbedPane stripNow(final Frame window, final String name) {
        return window == null ? null : find(window, JTabbedPane.class, t -> name.equals(t.getName()));
    }

    /// Awaits the main window's tabs.
    private static JTabbedPane mainTabs() {
        return await("the main tabs", FloatWindowUiTest::mainTabsNow);
    }

    private static JTabbedPane mainTabsNow() {
        return stripNow(mainFrame(), MAIN_TABS);
    }

    private static boolean holds(final Frame window, final String name, final PanelId id) {
        final JTabbedPane tabs = stripNow(window, name);
        return tabs != null && indexOf(tabs, id) >= 0;
    }

    private static boolean inFront(final Frame window, final String name, final PanelId id) {
        final JTabbedPane tabs = stripNow(window, name);
        return tabs != null && tabs.getSelectedIndex() >= 0 && tabs.getSelectedIndex() == indexOf(tabs, id);
    }

    private static int indexOf(final JTabbedPane tabs, final PanelId id) {
        for (int i = 0; i < tabs.getTabCount(); i++) {
            if (tabs.getComponentAt(i) instanceof final EditorPanel p && p.panel().id().equals(id)) {
                return i;
            }
        }
        return -1;
    }

    private static EditorPanel panelIn(final JTabbedPane tabs, final PanelId id) {
        return (EditorPanel) tabs.getComponentAt(indexOf(tabs, id));
    }

    /// The panel's editor in `tabs` is `area` itself, with the text and the caret the test gave it.
    private static void assertEditor(final JTabbedPane tabs, final PanelId id, final JTextComponent area)
            throws Exception {
        assertThat(onEdt(() -> panelIn(tabs, id).editor().area())).as("the same editor").isSameAs(area);
        final String text = onEdt(area::getText);
        assertThat(text).isEqualTo("select 41 + 1");
        assertThat(onEdt(area::getCaretPosition)).as("the caret").isEqualTo(6);
    }

    /// The user's close of `window`, as the desktop sends it.
    private static void close(final Window window) {
        Toolkit.getDefaultToolkit().getSystemEventQueue()
                .postEvent(new WindowEvent(window, WindowEvent.WINDOW_CLOSING));
    }

    // ---- menus and links

    /// A right-button press on the tab of panel `id`.
    private static void rightClickTab(final JTabbedPane tabs, final PanelId id) throws Exception {
        onEdt(() -> {
            final Rectangle tab = tabs.getBoundsAt(indexOf(tabs, id));
            tabs.dispatchEvent(new MouseEvent(tabs, MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(),
                    InputEvent.BUTTON3_DOWN_MASK, tab.x + tab.width / 2, tab.y + tab.height / 2, 1, true,
                    MouseEvent.BUTTON3));
            return null;
        });
    }

    /// Clicks the enabled item `text` of the menu just opened, then closes the menu.
    private static void clickItem(final String text) throws Exception {
        final JMenuItem item = await("the menu's " + text, () -> openItem(text));
        onEdt(() -> {
            item.doClick(0);
            if (SwingUtilities.getAncestorOfClass(JPopupMenu.class, item) instanceof final JPopupMenu m) {
                m.setVisible(false);
            }
            MenuSelectionManager.defaultManager().clearSelectedPath();
            return null;
        });
    }

    /// The enabled item `text` of a popup menu open now; null when there is none.
    private static JMenuItem openItem(final String text) {
        for (final MenuElement e : MenuSelectionManager.defaultManager().getSelectedPath()) {
            if (e instanceof final JPopupMenu m && m.isVisible()) {
                for (final Component c : m.getComponents()) {
                    if (c instanceof final JMenuItem i && text.equals(i.getText()) && i.isEnabled()) {
                        return i;
                    }
                }
            }
        }
        return null;
    }

    /// A left double click, as the desktop delivers it, on the link `text` of the rendered page showing in `window`.
    private static void followLink(final Frame window, final String text) throws Exception {
        followLink(window, text, () -> { });
    }

    /// As above, `then` run before the event thread takes anything else.
    private static void followLink(final Frame window, final String text, final Runnable then) throws Exception {
        final HtmlPane pane = await("the page with " + text, () -> find(window, HtmlPane.class,
                (final HtmlPane p) -> p.isShowing() && p.getWidth() > 0 && textOf(p).contains(text)));
        onEdt(() -> {
            final Rectangle2D r = pane.modelToView2D(textOf(pane).indexOf(text) + 1);
            final Point at = new Point((int) r.getCenterX(), (int) r.getCenterY());
            for (int clicks = 1; clicks <= 2; clicks++) {
                click(pane, MouseEvent.MOUSE_PRESSED, InputEvent.BUTTON1_DOWN_MASK, at, clicks);
                click(pane, MouseEvent.MOUSE_RELEASED, 0, at, clicks);
                click(pane, MouseEvent.MOUSE_CLICKED, 0, at, clicks);
            }
            then.run();
            return null;
        });
    }

    private static void click(final Component c, final int id, final int modifiers, final Point at, final int clicks) {
        c.dispatchEvent(new MouseEvent(c, id, System.currentTimeMillis(), modifiers, at.x, at.y, clicks, false,
                MouseEvent.BUTTON1));
    }

    private static String textOf(final HtmlPane pane) {
        try {
            return pane.getDocument().getText(0, pane.getDocument().getLength());
        } catch (final BadLocationException e) {
            throw new AssertionError("the page's own length is out of its text", e);
        }
    }

    // ---- shells

    private static TerminalPort.Terminal terminal(final TerminalPort terminals, final PanelId panel) {
        return terminals.list().stream().filter(t -> t.panel().equals(panel)).findFirst().orElseThrow();
    }

    /// Types `line` in the panel's shell, once it takes input.
    private static void type(final TerminalPort terminals, final PanelId panel, final String line) {
        until("the shell takes " + line, () -> !terminals.send(panel, line, true).startsWith("refused"));
    }

    /// The shell answers now, `where` in its answer, with the variable set before the panel moved.
    private static void assertAnswers(final TerminalPort terminals, final PanelId panel, final String where) {
        final long since = terminal(terminals, panel).next();
        type(terminals, panel, "echo " + where + "-$((kept+1))");
        // at most 200 lines and 65,536 characters: far more than one answer, which a prompt may stand before
        until("the shell's answer, " + where, () -> terminals.read(panel, since, 200, 65_536).orElseThrow().text()
                .lines().anyMatch(line -> line.endsWith(where + "-42")));
    }

    // ---- panels and sessions

    /// The id of a floating window no panel is in yet.
    private static String newWindow() {
        return PanelId.random().value();
    }

    /// Adds a panel of comando's own and awaits its tab in the main window.
    private static PanelId addPanel(final App app, final String title) {
        final PanelId id = PanelId.random();
        app.loop().dispatch(new Intent.AddPanel(id, title));
        until("the tab of " + title, () -> onEdt(() -> holds(mainFrame(), MAIN_TABS, id)));
        return id;
    }

    /// Opens `file` as a link to it does, and awaits its panel in front in the main window.
    private static PanelId open(final App app, final Path file) {
        app.loop().dispatch(new Intent.OpenFile("", file.toString(), 0));
        final String title = file.getFileName().toString();
        final PanelId id = await("the panel of " + title, () -> titled(app, title));
        until(title + " in front", () -> onEdt(() -> inFront(mainFrame(), MAIN_TABS, id)));
        return id;
    }

    /// The panel titled `title`; null when there is none.
    private static PanelId titled(final App app, final String title) {
        return app.loop().state().panels().stream().filter(p -> p.title().equals(title)).map(PanelState::id)
                .findFirst().orElse(null);
    }

    /// The panel of `session`; null when there is none.
    private static PanelId panelOf(final App app, final String session) {
        return app.loop().state().panels().stream().filter(p -> p.session().equals(session)).map(PanelState::id)
                .findFirst().orElse(null);
    }

    /// `session` writes `text`, as the message `message` of its conversation.
    private static void say(final App app, final String session, final String message, final String text) {
        app.transcripts().of(session).append(new Block.AssistantText(message, 0, text, false, ""));
        app.transcripts().of(session).changed();
    }

    /// Whether the lower panel of `window` holds a conversation with `text` in it.
    private static boolean says(final Frame window, final String text) {
        final JTabbedPane lower = stripNow(window, LOWER_TABS);
        return lower != null && find(lower, TranscriptCanvas.class,
                (final TranscriptCanvas c) -> c.markdown().contains(text)) != null;
    }

    private static boolean warned(final App app, final String text) {
        return app.loop().state().notices().stream()
                .anyMatch(n -> n.level() == Notice.Level.WARN && n.text().equals(text));
    }

    // ---- the user

    /// A key pressed in `target`, as the desktop delivers it.
    private static void press(final Component target, final int modifiers, final int key) throws Exception {
        onEdt(() -> {
            target.dispatchEvent(new KeyEvent(target, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), modifiers, key,
                    KeyEvent.CHAR_UNDEFINED));
            return null;
        });
    }

    /// The dialog open now; null when there is none.
    private static JDialog question() {
        return Arrays.stream(Window.getWindows()).filter(Window::isShowing).filter(JDialog.class::isInstance)
                .map(JDialog.class::cast).findFirst().orElse(null);
    }

    /// Awaits a question and answers it with its button `text`.
    private static void answer(final String text) throws Exception {
        final JDialog dialog = await("the question", FloatWindowUiTest::question);
        final AbstractButton button = await("its " + text, () -> find(dialog, AbstractButton.class,
                (final AbstractButton b) -> text.equals(b.getText())));
        onEdt(() -> {
            button.doClick(0);
            return null;
        });
        until("the question answered", () -> onEdt(() -> !dialog.isShowing()));
    }

    /// Clicks Wrap up on the session bar of `window`.
    private static void wrapUp(final Frame window) throws Exception {
        final AbstractButton button = await("Wrap up", () -> find(window, AbstractButton.class,
                (final AbstractButton b) -> "Wrap up".equals(b.getAccessibleContext().getAccessibleName())
                        && b.isShowing() && b.isEnabled()));
        onEdt(() -> {
            button.doClick(0);
            return null;
        });
    }

    private static SessionState session(final App app, final String name) {
        return app.loop().state().session(name).orElseThrow();
    }

    // ---- the application

    /// Adds a session, which comes with its own panel, and awaits that panel's tab in the main window.
    private PanelId addSession(final App app, final String name) {
        app.loop().dispatch(new Intent.SaveSession("", SessionSpec.fresh(name, home.toString())));
        final PanelId id = await("the panel of " + name, () -> panelOf(app, name));
        until("the tab of " + name, () -> onEdt(() -> holds(mainFrame(), MAIN_TABS, id)));
        return id;
    }

    /// comando started on the test's own folders, its main window open; `onQuit` runs when it asks to quit.
    private App start(final Runnable onQuit) throws Exception {
        return start(home.resolve("no-claude"), onQuit);
    }

    /// The same, its sessions run by the program `claude`.
    private App start(final Path claude, final Runnable onQuit) throws Exception {
        final App app = new App(new AppConfig(home.resolve("data"), claude.toString(),
                home.resolve("projects"), false), "float", onQuit);
        try {
            app.start();
            until("the window", () -> app.loop().state().focused() != null && onEdt(() -> mainTabsNow() != null));
        } catch (final Exception | AssertionError e) {
            // the caller's try-with-resources holds the application only once it is returned
            app.close();
            throw e;
        }
        return app;
    }
}
