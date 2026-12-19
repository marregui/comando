package dev.marregui.comando.app;

import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Frame;
import java.awt.Graphics2D;
import java.awt.KeyboardFocusManager;
import java.awt.Point;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import javax.imageio.ImageIO;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLayeredPane;
import javax.swing.JPanel;
import javax.swing.JTabbedPane;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;

import org.awaitility.Awaitility;
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.NamedTheme;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;
import dev.marregui.comando.ui.panels.theme.ThemeChooser;

import static org.assertj.core.api.Assertions.assertThat;

/// A theme chosen from the swatch beside New panel fades in over the one before. Opens the window, so this runs in
/// `./gradlew :app:uiTest`.
/// - the ground and the tint are both applied at once, and the window shows the old theme's picture over the new one
/// - the picture is gone within a second, the window on the new ground
/// - the theme chosen already is applied without a fade
/// - a light theme puts the look and feel, the text and the title bars in light, and a dark one back
/// - the chooser closed with Esc opens again at the swatch's next click, at once
@EnabledIfSystemProperty(named = "comando.uiTests", matches = "true")
class ThemeFadeUiTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    /** The layer the fade puts the old window's picture on. */
    private static final int FADE_LAYER = JLayeredPane.DRAG_LAYER + 1;

    @TempDir
    Path home;

    /// Picking Midnight and electric blue from the swatch's menu sets both at once and lays the old picture over the
    /// window; within a second it is gone and the look's background is midnight's. Picking it again lays no picture.
    @Test
    void aThemeChosenFadesInOverTheOneBefore() throws Exception {
        try (final App app = new App(new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false),
                "theme-fade", () -> {
        })) {
            app.start();
            final StateLoop loop = app.loop();
            Awaitility.await("the window").atMost(Duration.ofSeconds(20)).until(()
                    -> loop.state().focused() != null && onEdt(() -> frame() != null));
            Awaitility.await("laid out").atMost(WAIT).until(() -> onEdt(() -> frame().getHeight()) > 400);
            assertThat(onEdt(Theme::groundChosen)).isEqualTo(Ground.GRAPHITE);

            pick(NamedTheme.MIDNIGHT_BLUE);
            assertThat(onEdt(() -> Theme.groundChosen() + "/" + Theme.tint())).as("both in one choice").isEqualTo("MIDNIGHT/ELECTRIC_BLUE");
            assertThat(onEdt(ThemeFadeUiTest::fading)).as("the old theme's picture over the window").isTrue();
            Awaitility.await("the fade ends").atMost(Duration.ofSeconds(2)).until(() -> !onEdt(ThemeFadeUiTest::fading));
            assertThat(onEdt(() -> UIManager.getColor("Panel.background").getRGB())).isEqualTo(Ground.MIDNIGHT.color.getRGB());

            pick(NamedTheme.MIDNIGHT_BLUE);
            assertThat(onEdt(ThemeFadeUiTest::fading)).as("the theme chosen already: no fade").isFalse();
        } finally {
            onEdt(() -> {
                Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
                return null;
            });
        }
    }

    /// The chooser handles D, L and Esc from a card. After Esc, the swatch reopens it at once.
    @Test
    void aChooserClosedWithEscOpensAgainAtOnce() throws Exception {
        try (final App app = new App(new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false),
                "theme-reopen", () -> {
        })) {
            app.start();
            final StateLoop loop = app.loop();
            Awaitility.await("the window").atMost(Duration.ofSeconds(20)).until(()
                    -> loop.state().focused() != null && onEdt(() -> frame() != null));
            for (int round = 0; round < 2; round++) {
                final JPanel chooser = onEdt(() -> {
                    swatch().doClick(0);
                    return chooser();
                });
                assertThat(chooser).as("the chooser open, round " + round).isNotNull();
                onEdt(() -> {
                    final JButton card = find(chooser, JButton.class,
                            b -> NamedTheme.GRAPHITE_GOLD.label.equals(b.getAccessibleContext().getAccessibleName()));
                    final JComponent toggle = find(chooser, JComponent.class,
                            c -> "Dark or light".equals(c.getAccessibleContext().getAccessibleName()));
                    key(card, KeyEvent.VK_L, 'l');
                    assertThat(toggle.getAccessibleContext().getAccessibleDescription()).isEqualTo("Light");
                    key(card, KeyEvent.VK_D, 'd');
                    assertThat(toggle.getAccessibleContext().getAccessibleDescription()).isEqualTo("Dark");
                    key(card, KeyEvent.VK_ESCAPE, (char) KeyEvent.VK_ESCAPE);
                    return null;
                });
                assertThat(onEdt(ThemeFadeUiTest::chooser)).as("closed by Esc").isNull();
            }
        }
    }

    /// A press in the SQL editor during Light to Dark dismisses the chooser in the same event, reaches the editor,
    /// and keeps Dark selected. The next click on the swatch opens it again.
    @Test
    void anEditorClickDismissesTheChooserDuringTheFade() throws Exception {
        try (final App app = new App(new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false), "theme-dismiss", () -> {
        })) {
            app.start();
            Awaitility.await("the editor laid out").atMost(WAIT).until(() -> onEdt(() ->
                    find(frame(), RSyntaxTextArea.class, e -> e.isShowing() && e.getWidth() > 0) != null));
            pick(NamedTheme.PAPER_OCHRE);
            assertThat(onEdt(Theme::light)).isTrue();
            onEdt(() -> {
                final JFrame window = frame();
                click(window, centreIn(swatch(), window));
                final JPanel chooser = chooser();
                assertThat(chooser).as("the chooser opens inside the workbench").isNotNull();
                final JComponent toggle = find(chooser, JComponent.class,
                        c -> "Dark or light".equals(c.getAccessibleContext().getAccessibleName()));
                click(window, centreIn(toggle, window));
                return null;
            });
            Awaitility.await("a click during the fade to dark").atMost(WAIT).until(() -> onEdt(() -> {
                if (Theme.light() || !fading()) {
                    return false;
                }
                final JFrame window = frame();
                final JPanel chooser = chooser();
                assertThat(chooser).as("the live chooser during the fade").isNotNull();
                assertThat(SwingUtilities.getWindowAncestor(chooser)).isSameAs(window);
                final RSyntaxTextArea editor = find(window, RSyntaxTextArea.class, Component::isShowing);
                final AtomicReference<MouseEvent> press = new AtomicReference<>();
                editor.addMouseListener(new MouseAdapter() {
                    @Override
                    public void mousePressed(final MouseEvent event) {
                        press.set(event);
                    }
                });
                click(window, SwingUtilities.convertPoint(editor, 10, 10, window));
                assertThat(press.get()).as("the same press reaches the editor").isNotNull();
                assertThat(chooser.isShowing()).as("the chooser dismisses immediately").isFalse();
                assertThat(fading()).as("the workbench is still fading").isTrue();
                assertThat(NamedTheme.chosen()).contains(NamedTheme.GRAPHITE_GOLD);
                final Point at = centreIn(swatch(), window);
                click(window, at);
                assertThat(chooser()).as("the swatch reopens the chooser").isNotNull();
                click(window, at);
                assertThat(chooser()).as("the swatch closes the open chooser").isNull();
                click(window, at);
                final JButton close = find(chooser(), JButton.class,
                        b -> "Close the theme chooser".equals(b.getAccessibleContext().getAccessibleName()));
                click(window, centreIn(close, window));
                assertThat(chooser()).as("the close button dismisses the chooser").isNull();
                return true;
            }));
        }
    }

    /// A theme file in the data root's `themes` folder is offered after the fourteen built in, by its label, and chosen
    /// from the swatch it applies its own ground and tint and is kept by its id; a broken file beside it is left out
    /// with a notice that names it.
    @Test
    void aThemeFileInTheDataRootIsOfferedAndChosen() throws Exception {
        final Path themes = Files.createDirectories(home.resolve("data").resolve("themes"));
        Files.writeString(themes.resolve("ink_rose.json"), """
                {"id": "ink_rose", "label": "Ink and rose", "mode": "dark", "ground": {"label": "Ink", "color": "#14101A"},
                 "tint": {"label": "Rose", "highlight": "#FFE3EC", "body": "#F2A7C0", "shade": "#B5627F"}}
                """);
        Files.writeString(themes.resolve("broken.json"), "{\"id\": ");
        try (final App app = new App(new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false),
                "theme-file", () -> {
        })) {
            app.start();
            final StateLoop loop = app.loop();
            Awaitility.await("the window").atMost(Duration.ofSeconds(20)).until(()
                    -> loop.state().focused() != null && onEdt(() -> frame() != null));
            Awaitility.await("the notice for the broken file").atMost(WAIT).until(() -> loop.state().notices().stream()
                    .anyMatch(n -> n.text().startsWith("Theme file left out: broken.json: not JSON")));
            assertThat(NamedTheme.values()).extracting(t -> t.label).hasSize(15).last().isEqualTo("Ink and rose");

            pick(NamedTheme.withId("ink_rose").orElseThrow());
            assertThat(onEdt(() -> Theme.groundChosen().name() + "/" + Theme.tint().name())).isEqualTo("INK_ROSE/INK_ROSE");
            assertThat(onEdt(() -> UIManager.getColor("Panel.background").getRGB())).isEqualTo(0xFF14101A);
            Awaitility.await("kept by its id").atMost(WAIT).until(() -> Files.readString(home.resolve("data").resolve("settings.json"))
                    .matches("(?s).*\"theme\\.id\"\\s*:\\s*\"ink_rose\".*"));
        } finally {
            onEdt(() -> {
                Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
                return null;
            });
        }
    }

    /// Paper and ochre, chosen from the swatch, puts the window on the light look and feel: the panels on paper, the
    /// transcript's text dark, each window's title bar light; choosing a dark theme again puts all of it back. With
    /// `-Dcomando.lightShot=<file>` the light window is also written to that PNG, to be looked at.
    @Test
    void aLightThemeTurnsTheWholeWindowLightAndBack() throws Exception {
        try (final App app = new App(new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false),
                "theme-light", () -> {
        })) {
            app.start();
            final StateLoop loop = app.loop();
            Awaitility.await("the window").atMost(Duration.ofSeconds(20)).until(()
                    -> loop.state().focused() != null && onEdt(() -> frame() != null));
            Awaitility.await("laid out").atMost(WAIT).until(() -> onEdt(() -> frame().getHeight()) > 400);

            pick(NamedTheme.PAPER_OCHRE);
            Awaitility.await("the fade ends").atMost(Duration.ofSeconds(2)).until(() -> !onEdt(ThemeFadeUiTest::fading));
            assertThat(onEdt(() -> UIManager.getLookAndFeel().getName())).as("the light look and feel").contains("Light");
            assertThat(onEdt(() -> UIManager.getColor("Panel.background").getRGB())).isEqualTo(Ground.PAPER.color.getRGB());
            assertThat(onEdt(() -> Theme.TRANSCRIPT_TEXT.getRGB())).as("the transcript's text, dark").isEqualTo(0xFF2B2620);
            assertThat(onEdt(() -> frame().getRootPane().getClientProperty("apple.awt.windowAppearance"))).isEqualTo("NSAppearanceNameAqua");
            shoot("");

            pick(NamedTheme.GRAPHITE_GOLD);
            Awaitility.await("the fade ends").atMost(Duration.ofSeconds(2)).until(() -> !onEdt(ThemeFadeUiTest::fading));
            assertThat(onEdt(() -> UIManager.getLookAndFeel().getName())).as("dark again").contains("Dark");
            shoot("-dark");
            assertThat(onEdt(() -> Theme.TRANSCRIPT_TEXT.getRGB())).isEqualTo(0xFFE2DCCD);
            assertThat(onEdt(() -> frame().getRootPane().getClientProperty("apple.awt.windowAppearance"))).isEqualTo("NSAppearanceNameDarkAqua");
        } finally {
            onEdt(() -> {
                Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
                return null;
            });
        }
    }

    /// The picture of the new theme the fade ends on, taken once the window has settled, is the window as it paints
    /// once the fade is over, so nothing jumps when the pictures go; and one picture lies over the window, opaque, so
    /// the window under it is not painted at each frame. Before, FlatLaf's fade took its second picture at once, 2.7 %
    /// of whose pixels differed from the window after it (the panel's header, the plan's usage). Checked from Graphite
    /// and gold to Paper and ochre and back, at most 0.5 % of the pixels apart (a caret's blink, an antialiased edge).
    @Test
    void theFadeEndsOnTheWindowAsItThenPaints() throws Exception {
        try (final App app = new App(new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false),
                "theme-end", () -> {
        })) {
            app.start();
            final StateLoop loop = app.loop();
            Awaitility.await("the window").atMost(Duration.ofSeconds(20)).until(()
                    -> loop.state().focused() != null && onEdt(() -> frame() != null));
            Awaitility.await("laid out").atMost(WAIT).until(() -> onEdt(() -> frame().getHeight()) > 400);
            for (final NamedTheme t : new NamedTheme[]{NamedTheme.PAPER_OCHRE, NamedTheme.GRAPHITE_GOLD}) {
                // the switch turns the window to the twin: its knob slides, then the fade runs
                flip(t.ground.light);
                Awaitility.await("the fade under way, to " + t.label).atMost(Duration.ofSeconds(2)).pollInterval(Duration.ofMillis(10))
                        .until(() -> onEdt(ThemeFadeUiTest::fading));
                final Component[] layer = onEdt(() -> frame().getLayeredPane().getComponentsInLayer(FADE_LAYER));
                assertThat(layer).as("one picture over the window").hasSize(1)
                        .allMatch(c -> c.getClass().getName().endsWith("ThemeFade$Picture")).allMatch(Component::isOpaque);
                final BufferedImage end = onEdt(() -> newPicture(layer[0]));
                assertThat(end).as("the picture of the new theme, taken").isNotNull();
                Awaitility.await("the fade ends").atMost(Duration.ofSeconds(2)).until(() -> !onEdt(ThemeFadeUiTest::fading));
                final BufferedImage live = onEdt(() -> shoot(frame()));
                closeChooser();
                assertThat(onEdt(Theme::groundChosen)).as("the twin chosen by the switch").isEqualTo(t.ground);
                final String shot = System.getProperty("comando.lightShot");
                if (shot != null) {
                    ImageIO.write(end, "png", Path.of(shot.replace(".png", "-end-" + t.id + ".png")).toFile());
                    ImageIO.write(live, "png", Path.of(shot.replace(".png", "-live-" + t.id + ".png")).toFile());
                }
                assertThat(apart(end, live)).as("pixels apart between the fade's end and the window, to " + t.label).isLessThan(0.005);
            }
        } finally {
            onEdt(() -> {
                Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
                return null;
            });
        }
    }

    /// A panel in a tab behind when a light theme is chosen shows it the first time its tab comes forward: the window,
    /// painted in the same event as the tab is selected, holds no pixel of the dark ground before (no blink of the
    /// old ground before the new one). And back to dark.
    @Test
    void aTabBehindShowsTheNewThemeTheFirstTimeItComesForward() throws Exception {
        final Path one = Files.writeString(home.resolve("one.md"), "# One\n\nText.\n");
        final Path two = Files.writeString(home.resolve("two.md"), "# Two\n\nText.\n");
        try (final App app = new App(new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false),
                "theme-tabs", () -> {
        })) {
            app.start();
            final StateLoop loop = app.loop();
            Awaitility.await("the window").atMost(Duration.ofSeconds(20)).until(()
                    -> loop.state().focused() != null && onEdt(() -> frame() != null));
            loop.dispatch(new Intent.OpenFile("", one.toString(), 0));
            Awaitility.await("one's panel").atMost(WAIT).until(() -> loop.state().focusedPanel().title().equals("one.md"));
            loop.dispatch(new Intent.OpenFile("", two.toString(), 0));
            Awaitility.await("two's panel").atMost(WAIT).until(() -> loop.state().focusedPanel().title().equals("two.md"));
            Awaitility.await("laid out").atMost(WAIT).until(() -> onEdt(() -> frame().getHeight()) > 400);
            final JTabbedPane tabs = onEdt(() -> find(frame(), JTabbedPane.class, t -> "workspace".equals(t.getName())));
            for (final NamedTheme t : new NamedTheme[]{NamedTheme.PAPER_OCHRE, NamedTheme.GRAPHITE_GOLD}) {
                final Color before = Theme.groundChosen().color;
                pick(t);
                Awaitility.await("the fade ends").atMost(Duration.ofSeconds(2)).until(() -> !onEdt(ThemeFadeUiTest::fading));
                for (int round = 0; round < 2; round++) {
                    final BufferedImage first = onEdt(() -> {
                        tabs.setSelectedIndex((tabs.getSelectedIndex() + 1) % tabs.getTabCount());
                        final JFrame f = frame();
                        f.validate();
                        return paint(f);
                    });
                    final String shot = System.getProperty("comando.lightShot");
                    if (shot != null) {
                        ImageIO.write(first, "png", Path.of(shot.replace(".png", "-tab-" + t.id + "-" + round + ".png")).toFile());
                    }
                    assertThat(share(first, before)).as("pixels of the ground before, a tab brought forward after " + t.label)
                            .isLessThan(0.001);
                }
            }
        } finally {
            onEdt(() -> {
                Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
                return null;
            });
        }
    }

    /** The share of {@code img}'s pixels that are {@code c}. */
    private static double share(final BufferedImage img, final Color c) {
        final int rgb = c.getRGB() & 0xFFFFFF;
        long n = 0;
        for (int y = 0; y < img.getHeight(); y++) {
            for (int x = 0; x < img.getWidth(); x++) {
                if ((img.getRGB(x, y) & 0xFFFFFF) == rgb) {
                    n++;
                }
            }
        }
        return (double) n / ((long) img.getWidth() * img.getHeight());
    }

    /** The picture of the new theme a fade's layer holds. */
    private static BufferedImage newPicture(final Component picture) throws Exception {
        final Field f = picture.getClass().getDeclaredField("now");
        f.setAccessible(true);
        return (BufferedImage) f.get(picture);
    }

    /** The window's layered pane painted at the screen's scale, as the fade takes its pictures. */
    private static BufferedImage shoot(final JFrame f) {
        final AffineTransform scale = f.getGraphicsConfiguration().getDefaultTransform();
        final JComponent pane = f.getLayeredPane();
        final BufferedImage img = new BufferedImage((int) Math.ceil(pane.getWidth() * scale.getScaleX()),
                (int) Math.ceil(pane.getHeight() * scale.getScaleY()), BufferedImage.TYPE_INT_RGB);
        final Graphics2D g = img.createGraphics();
        g.scale(scale.getScaleX(), scale.getScaleY());
        pane.paint(g);
        g.dispose();
        return img;
    }

    /** The window's content as it paints, without what lies over it: the fade's picture, a popup. */
    private static BufferedImage paint(final JFrame f) {
        final BufferedImage img = new BufferedImage(f.getContentPane().getWidth(), f.getContentPane().getHeight(), BufferedImage.TYPE_INT_RGB);
        final Graphics2D g = img.createGraphics();
        f.getContentPane().paint(g);
        g.dispose();
        return img;
    }

    /** The share of pixels that differ between {@code a} and {@code b}, the same size. */
    private static double apart(final BufferedImage a, final BufferedImage b) {
        final int w = Math.min(a.getWidth(), b.getWidth());
        final int h = Math.min(a.getHeight(), b.getHeight());
        long differ = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if ((a.getRGB(x, y) & 0xFFFFFF) != (b.getRGB(x, y) & 0xFFFFFF)) {
                    differ++;
                }
            }
        }
        return (double) differ / ((long) w * h);
    }

    /** Writes the window to the PNG {@code -Dcomando.lightShot} names, {@code suffix} before its extension; given none, nothing. */
    private static void shoot(final String suffix) throws Exception {
        final String shot = System.getProperty("comando.lightShot");
        if (shot == null) {
            return;
        }
        onEdt(() -> {
            final JFrame f = frame();
            final BufferedImage img = new BufferedImage(f.getWidth(), f.getHeight(), BufferedImage.TYPE_INT_RGB);
            final Graphics2D g = img.createGraphics();
            f.paint(g);
            g.dispose();
            ImageIO.write(img, "png", Path.of(shot.replace(".png", suffix + ".png")).toFile());
            return null;
        });
    }

    /**
     * Opens the theme chooser from the swatch, as a click does, clicks {@code theme}'s card, and closes the chooser
     * with Esc, as the user does once done trying.
     */
    private static void pick(final NamedTheme theme) throws Exception {
        flip(theme.ground.light);
        Awaitility.await("the switch at the theme's mode").atMost(WAIT).until(() -> onEdt(Theme::light) == theme.ground.light);
        Awaitility.await("the fade of the switch ends").atMost(Duration.ofSeconds(2)).until(() -> !onEdt(ThemeFadeUiTest::fading));
        onEdt(() -> {
            final JPanel chooser = chooser();
            final JButton card = find(chooser, JButton.class,
                    b -> b.isShowing() && theme.label.equals(b.getAccessibleContext().getAccessibleName()));
            assertThat(card).as("the chooser's card for " + theme.label).isNotNull();
            final String shot = System.getProperty("comando.lightShot");
            if (shot != null) {
                chooser.validate();
                final BufferedImage img = new BufferedImage(chooser.getWidth(), chooser.getHeight(),
                        BufferedImage.TYPE_INT_RGB);
                final Graphics2D g = img.createGraphics();
                chooser.paint(g);
                g.dispose();
                ImageIO.write(img, "png", Path.of(shot.replace(".png", "-chooser-" + theme.id + ".png")).toFile());
            }
            card.doClick(0);
            assertThat(chooser.isShowing()).as("open after a choice, to try the next").isTrue();
            chooser.getActionMap().get("close").actionPerformed(null);
            return null;
        });
    }

    /** The theme chooser showing, or null. EDT only. */
    private static JPanel chooser() {
        return find(frame(), JPanel.class, p -> p.isShowing() && ThemeChooser.TITLE.equals(p.getName()));
    }

    private static JButton swatch() {
        return find(frame(), JButton.class,
                b -> "Choose the theme".equals(b.getAccessibleContext().getAccessibleName()));
    }

    private static Point centreIn(final Component component, final JFrame window) {
        return SwingUtilities.convertPoint(component, component.getWidth() / 2, component.getHeight() / 2, window);
    }

    /// Supplies the card as the focus target because the off-screen window never takes desktop focus.
    private static void key(final Component card, final int code, final char character) {
        KeyboardFocusManager.getCurrentKeyboardFocusManager().redispatchEvent(card,
                new KeyEvent(card, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, code, character));
    }

    /// Dispatches through the frame so AWT picks the actual target instead of the test choosing it.
    private static void click(final JFrame window, final Point at) {
        final long timeMillis = System.currentTimeMillis();
        window.dispatchEvent(new MouseEvent(window, MouseEvent.MOUSE_PRESSED, timeMillis, InputEvent.BUTTON1_DOWN_MASK,
                at.x, at.y, 1, false, MouseEvent.BUTTON1));
        window.dispatchEvent(new MouseEvent(window, MouseEvent.MOUSE_RELEASED, timeMillis, 0,
                at.x, at.y, 1, false, MouseEvent.BUTTON1));
        window.dispatchEvent(new MouseEvent(window, MouseEvent.MOUSE_CLICKED, timeMillis, 0,
                at.x, at.y, 1, false, MouseEvent.BUTTON1));
    }

    /** Opens the theme chooser from the swatch and flips its switch to {@code light}, without waiting. */
    private static void flip(final boolean light) throws Exception {
        onEdt(() -> {
            swatch().doClick(0);
            chooser().getActionMap().get(light ? "light" : "dark").actionPerformed(null);
            return null;
        });
    }

    /** Closes the theme chooser with Esc, as the user does once done trying. */
    private static void closeChooser() throws Exception {
        onEdt(() -> {
            chooser().getActionMap().get("close").actionPerformed(null);
            return null;
        });
    }

    /** Whether the window shows the fade's picture of the theme before. */
    private static boolean fading() {
        final JLayeredPane layers = frame().getLayeredPane();
        return layers.getComponentCountInLayer(FADE_LAYER) > 0;
    }

    private static JFrame frame() {
        for (final Frame f : Frame.getFrames()) {
            if (f instanceof JFrame j && f.isDisplayable() && f.getTitle().startsWith("comando")) {
                return j;
            }
        }
        return null;
    }

    private static <T extends Component> T find(final Component c, final Class<T> type, final Predicate<T> which) {
        if (c == null) {
            return null;
        }
        if (type.isInstance(c) && which.test(type.cast(c))) {
            return type.cast(c);
        }
        if (c instanceof Container k) {
            for (final Component child : k.getComponents()) {
                final T found = find(child, type, which);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private interface EdtCall<T> {
        T call() throws Exception;
    }

    private static <T> T onEdt(final EdtCall<T> call) throws Exception {
        final AtomicReference<T> out = new AtomicReference<>();
        final AtomicReference<Exception> err = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            try {
                out.set(call.call());
            } catch (final Exception e) {
                err.set(e);
            }
        });
        if (err.get() != null) {
            throw err.get();
        }
        return out.get();
    }
}
