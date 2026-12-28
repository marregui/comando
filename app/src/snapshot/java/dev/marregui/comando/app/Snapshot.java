package dev.marregui.comando.app;

import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.DefaultKeyboardFocusManager;
import java.awt.Font;
import java.awt.Frame;
import java.awt.Graphics2D;
import java.awt.KeyboardFocusManager;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Window;
import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import javax.swing.AbstractButton;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JList;
import javax.swing.JMenu;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JRootPane;
import javax.swing.JTabbedPane;
import javax.swing.JTextField;
import javax.swing.JToggleButton;
import javax.swing.JTree;
import javax.swing.SwingUtilities;
import javax.swing.event.HyperlinkEvent;
import javax.swing.text.BadLocationException;
import javax.swing.text.View;
import javax.swing.text.html.ImageView;
import javax.swing.tree.DefaultMutableTreeNode;

import com.jediterm.terminal.ui.JediTermWidget;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;

import dev.marregui.comando.claude.ClaudeSettings;
import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.KitRoot;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.SessionInfo;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.core.view.Layout;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.testkit.Await;
import dev.marregui.comando.ui.dialogs.folders.FoldersDialog;
import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.kit.text.LocalImages;
import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.NamedTheme;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;
import dev.marregui.comando.ui.widgets.transcript.render.TranscriptCanvas;

import static dev.marregui.comando.testkit.Swing.awaitInFrame;
import static dev.marregui.comando.testkit.Swing.find;
import static dev.marregui.comando.testkit.Swing.frame;
import static dev.marregui.comando.testkit.Swing.onEdt;

/**
 * Starts comando on a scratch data root, drives it with intents and paints the window to PNG files:
 * a visual check that needs no screen-recording permission.
 *
 * <pre>./gradlew :app:snapshot -Pout=/tmp/shots [-Plive=true]</pre>
 * With {@code live}, a real Claude Code session (haiku) is started, sent a prompt that uses comando's
 * tools, and its approvals are allowed, end to end.
 */
public final class Snapshot {

    private Snapshot() {
    }

    public static void main(final String[] args) throws Exception {
        final Path out = Path.of(args.length > 0 ? args[0] : "build/snapshots");
        int exit = 1;
        try {
            run(args, out);
            exit = 0;
        } catch (final Throwable e) {
            e.printStackTrace();
            shoot(out.resolve("failed.png"));
        } finally {
            // whatever failed, the picture of it included: the window's threads would keep the JVM alive
            System.exit(exit);
        }
    }

    /** A repository with a file changed, one added, one deleted, one untracked, and an ignored folder. */
    static Path sampleRepo(final Path repo) throws Exception {
        final Path src = Files.createDirectories(repo.resolve("src/main/java/demo"));
        final StringBuilder lane = new StringBuilder(
                "package demo;\n\n/** A lane of work: one writer, many readers. */\nfinal class Lane {\n\n");
        for (int i = 1; i <= 12; i++) {
            lane.append("    private long stamp").append(i).append(";\n");
        }
        lane.append("\n    long read() {\n        long s = stamp1;\n        return s + stamp2;\n    }\n\n    void "
                + "write(long v) {\n")
                .append("        stamp1 = v;\n        stamp2 = v * 2;\n    }\n}\n");
        Files.writeString(src.resolve("Lane.java"), lane);
        Files.writeString(src.resolve("Old.java"), "package demo;\n\nfinal class Old {\n}\n");
        Files.writeString(repo.resolve(".gitignore"), "dist/\n");
        Files.writeString(repo.resolve("README.md"),
                "# Demo\n\nA small lane of work.\n\n- one writer\n- many readers\n\n"
                + "| part | owner |\n|---|---|\n| lane | demo |\n");
        git(repo, "init", "-q");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "first");
        final String changed = lane.toString()
                .replace("    private long stamp7;\n", "")
                .replace("        return s + stamp2;",
                        "        // the reader takes its stamp before the data\n        return s + stamp2 + stamp3;")
                .replace("        stamp2 = v * 2;", "        stamp2 = v << 1;");
        Files.writeString(src.resolve("Lane.java"), changed);
        Files.writeString(src.resolve("Ring.java"), "package demo;\n\nfinal class Ring {\n}\n");
        Files.writeString(repo.resolve("README.md"),
                "# Demo\n\nA small lane of work, read by many.\n\n- one writer\n- many readers\n"
                + "- a stamp per read\n\n| part | owner |\n|---|---|\n| lane | demo team |\n");
        git(repo, "add", "src/main/java/demo/Ring.java");
        Files.delete(src.resolve("Old.java"));
        Files.writeString(Files.createDirectories(repo.resolve("notes")).resolve("todo.md"), "# To do\n");
        Files.writeString(Files.createDirectories(repo.resolve("dist")).resolve("bundle.js"), "x");
        return repo;
    }

    static void git(final Path dir, final String... args) throws Exception {
        final List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=snapshot", "-c", "user.email=s@s",
                "-c", "commit.gpgsign=false",
                "-c", "init.defaultBranch=main", "-C", dir.toString()));
        cmd.addAll(List.of(args));
        final Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        final String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        if (!p.waitFor(30, TimeUnit.SECONDS)) {
            throw new IllegalStateException("git did not end in time [args=" + String.join(" ", args)
                    + ", waitSeconds=30, output=" + output + ']');
        }
        if (p.exitValue() != 0) {
            throw new IllegalStateException("git failed [args=" + String.join(" ", args) + ", exit=" + p.exitValue()
                    + ", output=" + output + ']');
        }
    }

    /**
     * Runs {@code question} on the event thread and waits for it; false when it threw, so a caller that waits asks
     * again, or when this thread was interrupted, which it stays.
     */
    static boolean asked(final Runnable question) {
        try {
            SwingUtilities.invokeAndWait(question);
            return true;
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        } catch (final InvocationTargetException _) {
            return false;
        }
    }

    /** Whether the row labelled {@code label} of the tree named {@code name} is open; asked on the event thread. */
    static boolean rowExpanded(final String name, final String label) {
        final boolean[] open = new boolean[1];
        return asked(() -> {
            final JTree t = tree(name);
            for (int i = 0; t != null && i < t.getRowCount(); i++) {
                if (t.getPathForRow(i).getLastPathComponent() instanceof DefaultMutableTreeNode n
                        && n.getUserObject() instanceof ViewSpec.TreeNode node && node.label().equals(label)) {
                    open[0] = t.isExpanded(i);
                }
            }
        }) && open[0];
    }

    /** Whether the Kit tab knows the sample repository, so its row has the git icon and the flag. */
    static boolean repoMarked() {
        final boolean[] marked = new boolean[1];
        return asked(() -> {
            final JTree t = tree("Kit");
            for (int i = 0; t != null && i < t.getRowCount(); i++) {
                if (t.getPathForRow(i).getLastPathComponent() instanceof DefaultMutableTreeNode n
                        && n.getUserObject() instanceof ViewSpec.TreeNode node && node.label().equals("Repo")) {
                    final Rectangle r = t.getRowBounds(i);
                    final Component c = t.getCellRenderer()
                            .getTreeCellRendererComponent(t, n, false, true, false, i, false);
                    // the flag rides in a row of its own after the name
                    marked[0] = r != null && c instanceof JPanel;
                }
            }
        }) && marked[0];
    }

    /** A user's double click on the row labelled {@code label}: press, release and click, twice. */
    static void doubleClickRow(final JTree t, final String label) {
        for (int i = 0; i < t.getRowCount(); i++) {
            if (t.getPathForRow(i).getLastPathComponent() instanceof DefaultMutableTreeNode n
                    && n.getUserObject() instanceof ViewSpec.TreeNode node && node.label().equals(label)) {
                final Rectangle r = t.getRowBounds(i);
                final int x = r.x + 30;
                final int y = r.y + r.height / 2;
                for (int count = 1; count <= 2; count++) {
                    final long nowMillis = System.currentTimeMillis();
                    t.dispatchEvent(new MouseEvent(t, MouseEvent.MOUSE_PRESSED, nowMillis,
                            InputEvent.BUTTON1_DOWN_MASK, x, y, count, false, MouseEvent.BUTTON1));
                    t.dispatchEvent(new MouseEvent(t, MouseEvent.MOUSE_RELEASED, nowMillis, 0, x, y, count, false,
                            MouseEvent.BUTTON1));
                    t.dispatchEvent(new MouseEvent(t, MouseEvent.MOUSE_CLICKED, nowMillis, 0, x, y, count, false,
                            MouseEvent.BUTTON1));
                }
                return;
            }
        }
        throw new IllegalStateException("no row [label=" + label + ']');
    }

    /** Clicks the button whose accessible name is {@code name} in the open dialog titled {@code title}. */
    static void clickInDialog(final String title, final String name) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for (final Window w : Window.getWindows()) {
                if (w instanceof JDialog d && d.isVisible() && title.equals(d.getTitle())) {
                    final AbstractButton b = find(d.getContentPane(), AbstractButton.class,
                            x -> name.equals(x.getAccessibleContext().getAccessibleName()));
                    if (b == null) {
                        throw new IllegalStateException("no button [name=" + name + ", dialog=" + title + ']');
                    }
                    b.doClick();
                    return;
                }
            }
            throw new IllegalStateException("no dialog [title=" + title + ']');
        });
    }

    /**
     * Runs the Kit tab's command {@code id} as the user would: a right click on the tab's header, then its item in
     * the menu that opens. EDT only.
     */
    static void findCommand(final String id) {
        final String text = switch (id) {
            case "files.settings" -> "Configure " + FoldersDialog.title();
            default -> throw new IllegalArgumentException("unknown command [id=" + id + ']');
        };
        for (final Frame f : Frame.getFrames()) {
            if (f instanceof JFrame jf && f.isVisible()) {
                final AbstractButton tab = find(jf, AbstractButton.class,
                        b -> "Kit".equals(b.getAccessibleContext().getAccessibleName()));
                if (tab != null) {
                    tab.dispatchEvent(new MouseEvent(tab, MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(), 0, 4, 4,
                            1, true, MouseEvent.BUTTON3));
                    for (final Window w : Window.getWindows()) {
                        final JMenuItem item = find(w, JMenuItem.class,
                                b -> text.equals(b.getText()) && b.isShowing());
                        if (item != null) {
                            item.doClick();
                            return;
                        }
                    }
                }
            }
        }
        throw new IllegalStateException("no Kit tab item [id=" + id + ']');
    }

    /** Runs every task posted to the event thread before this call. */
    static void flushEdt() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
        });
    }

    /** Whether a dialog titled {@code title} is on screen; asked on the event thread. */
    static boolean dialogShown(final String title) {
        final boolean[] shown = new boolean[1];
        return asked(() -> {
            for (final Window w : Window.getWindows()) {
                shown[0] |= w instanceof JDialog d && d.isVisible() && title.equals(d.getTitle());
            }
        }) && shown[0];
    }

    /** Whether the visible window's tree {@code name} shows a row labelled {@code label}; asked on the event thread. */
    static boolean rowShown(final String name, final String label) {
        final boolean[] shown = new boolean[1];
        return asked(() -> {
            final JTree t = tree(name);
            for (int i = 0; t != null && i < t.getRowCount(); i++) {
                shown[0] |= t.getPathForRow(i).getLastPathComponent() instanceof DefaultMutableTreeNode n
                        && n.getUserObject() instanceof ViewSpec.TreeNode node && node.label().equals(label);
            }
        }) && shown[0];
    }

    /** The visible window's tree named {@code name}, or null. */
    static JTree tree(final String name) {
        for (final Frame f : Frame.getFrames()) {
            if (f instanceof JFrame jf && f.isVisible()) {
                final JTree t = find(jf.getContentPane(), JTree.class,
                        x -> name.equals(x.getAccessibleContext().getAccessibleName()));
                if (t != null) {
                    return t;
                }
            }
        }
        return null;
    }

    static AppState await(final StateLoop loop, final Predicate<AppState> done, final long millis) {
        try {
            return Awaitility.await("the state").atMost(Duration.ofMillis(millis)).until(loop::state, done);
        } catch (final ConditionTimeoutException _) {
            return null;
        }
    }

    /** Waits until the panel titled {@code title} is in front, then for the window to render that state. */
    static void showing(final StateLoop loop, final String title) throws Exception {
        if (await(loop, st -> st.focusedPanel().title().equals(title), 10_000) == null) {
            throw new IllegalStateException("no panel within 10 s [title=" + title + ']');
        }
        SwingUtilities.invokeAndWait(() -> {
        });
        SwingUtilities.invokeAndWait(() -> {
        });
    }

    /** Clicks the button named {@code name} in the visible window, as a user would. */
    static void button(final String name) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for (final Frame f : Frame.getFrames()) {
                if (f.isVisible()) {
                    final AbstractButton b = find(f, AbstractButton.class,
                            x -> x.isShowing() && name.equals(x.getAccessibleContext().getAccessibleName()));
                    if (b != null) {
                        b.doClick();
                        return;
                    }
                }
            }
            throw new IllegalStateException("no button [name=" + name + ']');
        });
    }

    /** Clicks the item at {@code path} in the window's menu bar ("Help", "Tutorial"), as a user would. */
    static void menuItem(final String... path) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for (final Frame f : Frame.getFrames()) {
                if (f instanceof JFrame jf && f.isVisible() && jf.getJMenuBar() != null) {
                    for (int i = 0; i < jf.getJMenuBar().getMenuCount(); i++) {
                        final JMenu m = jf.getJMenuBar().getMenu(i);
                        if (m != null && path[0].equals(m.getText()) && click(m, path, 1)) {
                            return;
                        }
                    }
                }
            }
            throw new IllegalStateException("no menu item [path=" + String.join(" > ", path) + ']');
        });
    }

    /** Brings a tab of the sidebar to the front by clicking its header, as a user would. */
    static void selectSidebarTab(final String title) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for (final Frame f : Frame.getFrames()) {
                if (f instanceof JFrame jf && f.isVisible()) {
                    final JToggleButton header = find(jf.getContentPane(), JToggleButton.class,
                            b -> title.equals(b.getText())
                                    || title.equals(b.getAccessibleContext().getAccessibleName()));
                    if (header != null) {
                        header.doClick();
                        return;
                    }
                }
            }
            throw new IllegalStateException("no sidebar tab [title=" + title + ']');
        });
    }

    /** Paints the open dialog titled {@code title} at twice its size on a dark ground, then closes it. */
    static void shootDialog(final String title, final Path file) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for (final Window w : Window.getWindows()) {
                if (w instanceof JDialog d && d.isVisible() && title.equals(d.getTitle())) {
                    final int margin = 40;
                    final Container content = d.getContentPane();
                    final BufferedImage img = new BufferedImage(2 * (content.getWidth() + 2 * margin),
                            2 * (content.getHeight() + 2 * margin),
                            BufferedImage.TYPE_INT_RGB);
                    final Graphics2D g = img.createGraphics();
                    g.setColor(new Color(0x111214));
                    g.fillRect(0, 0, img.getWidth(), img.getHeight());
                    g.scale(2, 2);
                    g.translate(margin, margin);
                    content.paint(g);
                    g.dispose();
                    d.dispose();
                    try {
                        ImageIO.write(img, "png", file.toFile());
                    } catch (final IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    return;
                }
            }
            throw new IllegalStateException("no dialog [title=" + title + ']');
        });
    }

    /** The visible window painted in each curated theme, half size, three a row, each named; then the default theme. */
    static void themes(final Path file) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for (final Frame f : Frame.getFrames()) {
                if (f instanceof JFrame jf && f.isVisible()) {
                    final JRootPane root = jf.getRootPane();
                    final NamedTheme[] themes = NamedTheme.values();
                    final int cols = 3;
                    final int cw = root.getWidth() / 2;
                    final int ch = root.getHeight() / 2;
                    final BufferedImage img = new BufferedImage(cols * cw,
                            (themes.length + cols - 1) / cols * (ch + 22), BufferedImage.TYPE_INT_RGB);
                    final Graphics2D g = img.createGraphics();
                    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                    for (int i = 0; i < themes.length; i++) {
                        Theme.ground(themes[i].ground);
                        Theme.tint(themes[i].tint);
                        root.validate();
                        final int x = i % cols * cw;
                        final int y = i / cols * (ch + 22);
                        g.setColor(Theme.ground());
                        g.fillRect(x, y, cw, 22);
                        g.setColor(Theme.TRANSCRIPT_TEXT);
                        g.drawString(themes[i].label, x + 8, y + 15);
                        final Graphics2D one = (Graphics2D) g.create(x, y + 22, cw, ch);
                        one.scale(0.5, 0.5);
                        root.paint(one);
                        one.dispose();
                    }
                    g.dispose();
                    Theme.ground(Ground.GRAPHITE);
                    Theme.tint(Tint.TREASURE);
                    try {
                        ImageIO.write(img, "png", file.toFile());
                    } catch (final IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            }
        });
    }

    static void shoot(final Path file) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for (final Frame f : Frame.getFrames()) {
                if (f instanceof JFrame jf && f.isVisible()) {
                    final BufferedImage img = new BufferedImage(jf.getRootPane().getWidth(),
                            jf.getRootPane().getHeight(), BufferedImage.TYPE_INT_RGB);
                    final Graphics2D g = img.createGraphics();
                    jf.getRootPane().paint(g);
                    g.dispose();
                    try {
                        ImageIO.write(img, "png", file.toFile());
                    } catch (final IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            }
        });
    }

    /**
     * Has comando take its window for the active one, as a user's is: this one opens off screen and never gets the
     * focus, and the folder tabs read no folder while no window of comando is active.
     */
    private static void activeWindow() {
        KeyboardFocusManager.setCurrentKeyboardFocusManager(new DefaultKeyboardFocusManager() {
            @Override
            public Window getActiveWindow() {
                return Stream.of(Frame.getFrames()).filter(Frame::isShowing).findFirst().orElse(null);
            }
        });
    }

    private static void run(final String[] args, final Path out) throws Exception {
        final boolean live = args.length > 1 && Boolean.parseBoolean(args[1]);
        Files.createDirectories(out);
        Files.deleteIfExists(out.resolve("failed.png"));
        final Path home = Files.createTempDirectory("comando-snapshot");
        final Path sampleRepo = sampleFolders(home);
        // the root as comando reads it before one is chosen, without a kit: the pictures are the same on every machine
        final AppConfig config = new AppConfig(home, ClaudeSettings.findExecutable(), KitRoot.current(), true);
        activeWindow();
        final App app = new App(config, "snapshot", () -> {
        });
        app.start();
        final StateLoop loop = app.loop();
        final String repo = Path.of(System.getProperty("user.dir")).getParent().toString();
        started(home, out);
        sampleViews(loop, repo, out);
        sessionsTab(loop, repo, out);
        markdownPreview(out);
        brainTab(loop, out);
        kitTab(loop, out);
        final PanelId first = loop.state().focused();
        documents(app, out);
        help(app, config, out);
        repository(loop, out);
        changes(loop, sampleRepo, out);
        selectSidebarTab("Sessions");
        loop.dispatch(new Intent.FocusPanel(first));
        expect(loop, "the first panel", st -> st.focused().equals(first), 5_000);
        flushEdt();
        plotAndTerminal(loop, out);
        loop.dispatch(new Intent.ApprovalAnswered(1L, new ApprovalDecision.Deny("snapshot")));
        loop.dispatch(new Intent.ApprovalAnswered(2L, new ApprovalDecision.Deny("snapshot")));

        if (args.length > 2 && !args[2].isEmpty()) {
            storedConversation(app, out, args[2]);
        }
        if (args.length > 3 && Boolean.parseBoolean(args[3])) {
            tools(loop, out);
        }
        if (live) {
            liveSession(app, out);
        }
        app.close();
        System.out.println("intent log in " + config.logDir());
        System.out.println("snapshots in " + out.toAbsolutePath());
    }

    /** The window as it starts, then a panel's file reloaded. */
    private static void started(final Path home, final Path out) throws Exception {
        awaitInFrame(RSyntaxTextArea.class, a -> a.getText().startsWith("-- Welcome to comando."));
        flushEdt();
        shoot(out.resolve("01-start.png"));
        // a panel's file edited outside comando, as by another editor or Claude's Edit tool, shows in its panel
        Files.writeString(home.resolve("panels").resolve("scratch.md"),
                "-- Edited outside comando, reloaded within a second.\nSELECT now();\n");
        awaitInFrame(RSyntaxTextArea.class, a -> a.getText().startsWith("-- Edited outside comando"));
        flushEdt();
        shoot(out.resolve("01b-reloaded-from-file.png"));
    }

    /** A table, a plot and a diff a session shows, and its two questions waiting. */
    private static void sampleViews(final StateLoop loop, final String repo, final Path out) throws Exception {
        loop.dispatch(new Intent.SaveSession("", SessionSpec.fresh("comando", repo).withModel("haiku")));
        loop.dispatch(new Intent.BindSession(loop.state().focused(), "comando"));
        loop.dispatch(new Intent.ShowView("comando", "primes", new ViewSpec.Table(List.of("n", "prime", "gap"),
                List.of(List.of("1", "2", "null"), List.of("2", "3", "1"), List.of("3", "5", "2"),
                        List.of("4", "7", "2"))), Placement.LOWER));
        final double[] x = new double[2000];
        final double[] y = new double[2000];
        final double[] z = new double[2000];
        final long startMillis = 1_760_000_000_000L;
        for (int i = 0; i < x.length; i++) {
            x[i] = startMillis + i * 60_000L;
            y[i] = 40 + 15 * Math.sin(i / 40.0) + (i % 300 == 0 ? 45 : 0);
            z[i] = 30 + 5 * Math.cos(i / 25.0);
        }
        loop.dispatch(new Intent.ShowView("comando", "delay", new ViewSpec.Plot("time", "delay (s)", true,
                List.of(new ViewSpec.Series("line-3", x, y), new ViewSpec.Series("line-4", x, z))), Placement.LOWER));
        loop.dispatch(new Intent.ShowView("comando", "Lane.java", new ViewSpec.Diff("db/Lane.java",
                "void cancel(long id) {\n    r.statement().cancel();\n}\n",
                "void cancel(long id) {\n    cancellers.execute(() -> r.statement().cancel());\n    "
                        + "timer.schedule(abort, 2, SECONDS);\n}\n"),
                Placement.SIDE));
        loop.dispatch(new Intent.ApprovalRequested(new Approval(1L, "comando", ApprovalKind.TOOL, "Bash",
                "{\"command\":\"./gradlew test\",\"description\":\"Run the tests\"}", "./gradlew test",
                System.currentTimeMillis())));
        loop.dispatch(new Intent.ApprovalRequested(new Approval(2L, "comando", ApprovalKind.QUESTION, "AskUserQuestion",
                "{\"questions\":[{\"question\":\"Which toolkit?\",\"options\":[{\"label\":\"Swing\"},"
                        + "{\"label\":\"JavaFX\"}]}]}",
                "Which toolkit?", System.currentTimeMillis())));
        loop.dispatch(new Intent.SelectLowerTab(LowerTab.APPROVALS));
        tabInFront("side", "Lane.java");
        tabInFront("lower", "Approvals (2)");
        shoot(out.resolve("02-approvals-and-side-diff.png"));
    }

    /** The sidebar's Sessions tab, then the sidebar hidden and shown again. */
    private static void sessionsTab(final StateLoop loop, final String repo, final Path out) throws Exception {
        // the Sessions tab: a running session with its context past the checkpoint's threshold, the mouse over its row
        loop.dispatch(new Intent.SaveSession("", SessionSpec.fresh("eden", repo).withModel("opus").withEffort("high")));
        loop.dispatch(new Intent.SessionStarted("eden"));
        loop.dispatch(new Intent.SessionInit("eden", new SessionInfo("e41164bc-160c-4e3e-b43b-3218489da4e1",
                "claude-opus-5-5", repo, "2.1.302", "default", List.of())));
        loop.dispatch(new Intent.SessionTurnEnded("eden", 0, 0.0, 128_000L, 200_000L, false, ""));
        loop.dispatch(new Intent.SessionBranch("eden", "main"));
        selectSidebarTab("Sessions");
        expect(loop, "eden's context", st -> st.session("eden").map(e -> e.contextWindow() > 0).orElse(false), 5_000);
        SwingUtilities.invokeAndWait(() -> {
            final JList<?> sessions = list("Sessions");
            if (sessions != null) {
                final Rectangle row = sessions.getCellBounds(0, 0);
                sessions.dispatchEvent(new MouseEvent(sessions, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0,
                        row.x + 80, row.y + 8, 0, false));
            }
        });
        // the shot paints on the event thread, after the hover: nothing to wait for
        shoot(out.resolve("02a-sidebar-sessions.png"));
        loop.dispatch(new Intent.Arrange(new Layout(Layout.Toggle.HIDE, Layout.Toggle.KEEP, Double.NaN)));
        Await.until("the sidebar hidden", () -> onEdt(
                () -> find(frame(), AbstractButton.class, Snapshot::hidesSidebar) == null));
        flushEdt();
        shoot(out.resolve("02b-sidebar-collapsed.png"));
        loop.dispatch(new Intent.Arrange(new Layout(Layout.Toggle.SHOW, Layout.Toggle.KEEP, Double.NaN)));
        awaitInFrame(AbstractButton.class, Snapshot::hidesSidebar);
        flushEdt();
    }

    /** The focused panel's Markdown preview, left as it was. */
    private static void markdownPreview(final Path out) throws Exception {
        // before the folder tabs: the focused panel's Markdown preview, on with its Preview button, off with Edit
        button("Preview");
        awaitInFrame(HtmlPane.class, _ -> true);
        flushEdt();
        shoot(out.resolve("02d-markdown-preview.png"));
        button("Edit");
    }

    /** The sidebar's Brain tab and its filter. */
    private static void brainTab(final StateLoop loop, final Path out) throws Exception {
        // the sidebar's Brain tab, clicked as a user would: the scratchpad as a row, opened as by a click
        selectSidebarTab("Brain");
        expect(loop, "the scratchpad's row", _ -> rowShown("Brain", "SCRATCHPAD"), 10_000);
        SwingUtilities.invokeAndWait(() -> {
            final JTree files = tree("Brain");
            if (files != null) {
                files.expandRow(0);
            }
        });
        // opening the row opens no panel; its tree is read meanwhile
        expect(loop, "the scratchpad's index", _ -> rowShown("Brain", "INDEX.md"), 10_000);
        shoot(out.resolve("02c-sidebar-files.png"));
        // its filter, typed as a user would, then cleared; it applies on the event thread: done when the call returns
        SwingUtilities.invokeAndWait(() -> filesFilter().setText("lane"));
        shoot(out.resolve("02c2-sidebar-files-filter.png"));
        SwingUtilities.invokeAndWait(() -> filesFilter().setText(""));
    }

    /** The sidebar's Kit tab and the memory's index; Sessions is in front again after it. */
    private static void kitTab(final StateLoop loop, final Path out) throws Exception {
        // the memory: its index leads it, and a double click opens it rendered, to edit like any file
        selectSidebarTab("Kit");
        SwingUtilities.invokeAndWait(() -> {
            final JTree files = tree("Kit");
            if (files != null) {
                files.expandRow(0);
                files.setSelectionRow(0);
            }
        });
        expect(loop, "the memory's index", _ -> rowShown("Kit", "MEMORY.md"), 10_000);
        SwingUtilities.invokeAndWait(() -> {
            final JTree files = tree("Kit");
            if (files != null) {
                final Rectangle row = files.getRowBounds(1);
                files.dispatchEvent(new MouseEvent(files, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(), 0,
                        row.x + 4, row.y + row.height / 2, 2, false, MouseEvent.BUTTON1));
            }
        });
        expect(loop, "the memory's panel",
                st -> st.panels().stream().anyMatch(p -> p.title().equals("MEMORY.md")), 10_000);
        shoot(out.resolve("02c3-sidebar-files-memory.png"));
        selectSidebarTab("Sessions");
    }

    /** Files opened from the folder tabs, and the window in every theme. */
    private static void documents(final App app, final Path out) throws Exception {
        final StateLoop loop = app.loop();
        // files opened from the folder tabs: a Markdown document opens rendered, its code in the editors' colours,
        // and a source file opens as text coloured as its language
        final Path docs = Files.createTempDirectory("comando-snapshot-docs");
        final Path plan = Files.writeString(docs.resolve("LANE-PLAN.md"), """
                # Lane plan

                The **writer** owns the file; readers take a *stamp* first.

                | Step | Owner |
                |---|---|
                | read | EDT |
                | write | store |

                ```mermaid
                flowchart LR
                    E[EDT] -->|edit| S[store]
                    S -->|write| F[(file)]
                    F -->|outside change| S
                ```

                ```java
                @Override
                public String write(String id, String text) throws IOException {
                    // the temporary file first, then the move
                    int tries = 3;
                    return "done";
                }
                ```
                """);
        final Path source = Files.writeString(docs.resolve("Lane.java"), """
                package dev.marregui.lane;

                /** One lane of the writer. */
                public final class Lane implements AutoCloseable {

                    private static final int SLOTS = 0x40;
                    private final String name;

                    @Override
                    public void close() {
                        if (name.isEmpty()) {
                            throw new IllegalStateException("closed twice: " + SLOTS);
                        }
                    }
                }
                """);
        SwingUtilities.invokeAndWait(() -> app.ui().openFile(plan));
        // the text stands in for the diagram until mmdc has drawn it or failed, which it does within 30 s
        Await.until("the document with its diagram", Duration.ofSeconds(40), () -> onEdt(
                () -> find(frame(), HtmlPane.class, (final HtmlPane p) -> p.isShowing()
                        && text(p).contains("Lane plan")
                        && !text(p).contains("drawing the diagram")
                        && imagesLoaded(p, p.getUI().getRootView(p))) != null));
        flushEdt();
        flushEdt();
        shoot(out.resolve("02e-markdown-document.png"));
        // a report with the pictures beside it, a PNG in images/ and an SVG in img/
        final Path report = reportWithPictures(docs);
        SwingUtilities.invokeAndWait(() -> app.ui().openFile(report));
        picturesRead(docs.resolve("images/p99-latency.png"), docs.resolve("img/write-path.svg"));
        awaitInFrame(HtmlPane.class,
                p -> text(p).contains("Lane report") && imagesLoaded(p, p.getUI().getRootView(p)));
        flushEdt();
        flushEdt();
        shoot(out.resolve("02e2-markdown-pictures.png"));
        // a link to a heading of another document, double-clicked in the report: the document opens at that heading
        final StringBuilder rollout = new StringBuilder("# Rollout\n\n");
        for (int i = 1; i <= 6; i++) {
            rollout.append("## ").append(i).append(". Stage ").append(i).append("\n\n");
            for (int j = 0; j < 8; j++) {
                rollout.append("Stage ").append(i).append(", check ").append(j)
                        .append(": the lane holds its p99 under 100 ms.\n\n");
            }
        }
        rollout.append("## 7. Rollback\n\nThe old writer comes back with one flag; nothing in the file changes.\n\n");
        for (int j = 0; j < 30; j++) {
            rollout.append("Rollback check ").append(j).append(".\n\n");
        }
        Files.writeString(docs.resolve("ROLLOUT.md"), rollout);
        followLink("Lane report", "ROLLOUT.md#7-rollback");
        showing(loop, "ROLLOUT.md");
        shoot(out.resolve("02e4-link-to-a-heading.png"));
        SwingUtilities.invokeAndWait(() -> app.ui().openFile(source));
        showing(loop, "Lane.java");
        awaitInFrame(RSyntaxTextArea.class, a -> a.getText().startsWith("package dev.marregui.lane"));
        flushEdt();
        shoot(out.resolve("02f-source-colours.png"));
        // the same window in every curated theme, half size, three a row (record 103)
        themes(out.resolve("02f2-themes.png"));
    }

    /** What the Help menu opens, and the About card. */
    private static void help(final App app, final AppConfig config, final Path out) throws Exception {
        final StateLoop loop = app.loop();
        // Help's tutorial and log open as documents from their files: the tutorial rendered, the log read-only at end
        menuItem("Help", "Tutorial");
        showing(loop, "tutorial.md");
        shoot(out.resolve("02g-help-tutorial.png"));
        // the snapshot logs to the console only: a log file as comando writes one
        final Path log = config.logDir().resolve("comando-0.log");
        Files.createDirectories(log.getParent());
        Files.writeString(log, String.join("\n",
                "2026-10-16 08:40:01.120 INFO  [main] dev.marregui.comando.app.App comando starting [version=snapshot]",
                "2026-10-16 08:40:01.410 INFO  [main] dev.marregui.comando.mcp.McpServer mcp server listening "
                        + "[url=http://127.0.0.1:50200/mcp]",
                "2026-10-16 08:40:02.003 INFO  [edt-watchdog] dev.marregui.comando.ui.shell.ComandoUi the EDT was busy "
                        + "for 310 ms [drawing] in=SunToolkit.awtLock comando=Items.fillRound:77",
                "2026-10-16 08:40:05.871 INFO  [claude-comando] dev.marregui.comando.claude.ClaudeAdapter claude "
                        + "started [session=comando, pid=4242, mode=RESUME]",
                ""));
        menuItem("Help", "Show the log");
        showing(loop, "comando-0.log");
        shoot(out.resolve("02h-help-log.png"));
        // Help's two sheets, each in the side pane: the keys, then Markdown
        for (final String[] sheet : new String[][]{{"Keyboard shortcuts", "Keyboard shortcuts", "02i-help-keys.png"},
                {"Markdown sheet", "Markdown", "02j-help-markdown.png"}}) {
            menuItem("Help", sheet[0]);
            expect(loop, sheet[1], st -> st.views().stream().anyMatch(v -> v.title().equals(sheet[1])), 5_000);
            // the view is drawn on the event thread after the state that holds it: done once the queue is through
            SwingUtilities.invokeAndWait(() -> { });
            shoot(out.resolve(sheet[2]));
        }
        // About comando, as the application menu opens it: the card alone, at the Retina scale it is seen at
        SwingUtilities.invokeAndWait(() -> app.ui().showAbout());
        shootDialog("About comando", out.resolve("02k-about.png"));
    }

    /** A git repository in the Kit tab, and its Changes view. */
    private static void repository(final StateLoop loop, final Path out) throws Exception {
        // a git repository among the folders: the Kit tab in git's colours, the Changes view beside the editor, and a
        // changed file compared side by side in the window that floats over comando's
        selectSidebarTab("Kit");
        SwingUtilities.invokeAndWait(() -> {
            final JTree files = tree("Kit");
            for (int i = 0; files != null && i < files.getRowCount(); i++) {
                if (files.getPathForRow(i).getLastPathComponent() instanceof DefaultMutableTreeNode n
                        && n.getUserObject() instanceof ViewSpec.TreeNode node && node.label().equals("Repo")) {
                    files.expandRow(i);
                }
            }
        });
        expect(loop, "the repository's folders", _ -> rowShown("Kit", "src"), 10_000);
        SwingUtilities.invokeAndWait(() -> {
            final JTree files = tree("Kit");
            for (int i = 0; files != null && i < files.getRowCount() && i < 60; i++) {
                if (files.getPathForRow(i).getLastPathComponent() instanceof DefaultMutableTreeNode n
                        && n.getUserObject() instanceof ViewSpec.TreeNode node && !node.children().isEmpty()) {
                    files.expandRow(i);
                }
            }
        });
        // the repository's row: git icon and flag; a double click opens the Changes view and leaves the row open
        expect(loop, "the repository's row", _ -> rowExpanded("Kit", "Repo") && repoMarked(), 15_000);
        SwingUtilities.invokeAndWait(() -> doubleClickRow(tree("Kit"), "Repo"));
        expect(loop, "the Changes view",
                st -> st.views().stream().anyMatch(v -> v.spec() instanceof ViewSpec.Changes), 10_000);
        if (!rowExpanded("Kit", "Repo")) {
            throw new IllegalStateException("the double click closed the repository's row");
        }
        expect(loop, "the changed file", _ -> rowShown(ViewSpec.Changes.TITLE, "Lane.java"), 15_000);
        flushEdt();
        shoot(out.resolve("02l-changes.png"));
    }

    /** Changed files compared in the floating window; the Changes view is closed after it. */
    private static void changes(final StateLoop loop, final Path sampleRepo, final Path out) throws Exception {
        loop.dispatch(new Intent.OpenChange(sampleRepo.toString(),
                new RepoStatus.FileChange("src/main/java/demo/Lane.java", "", RepoStatus.Kind.MODIFIED),
                ChangeAsk.OPEN));
        final String diffTitle = "src/main/java/demo/Lane.java — compared with HEAD";
        expect(loop, diffTitle, _ -> dialogShown(diffTitle), 10_000);
        // a read again of a file the window no longer shows never takes it back
        loop.dispatch(new Intent.OpenChange(sampleRepo.toString(),
                new RepoStatus.FileChange("src/main/java/demo/Ring.java", "", RepoStatus.Kind.ADDED),
                ChangeAsk.REFRESH));
        loop.dispatch(new Intent.OpenChange(sampleRepo.toString(),
                new RepoStatus.FileChange("src/main/java/demo/Lane.java", "", RepoStatus.Kind.MODIFIED),
                ChangeAsk.REFRESH));
        expect(loop, diffTitle, _ -> dialogShown(diffTitle), 10_000);
        // the diff scrolls to its first difference in a task it posts after the layout that sizes the texts
        flushEdt();
        flushEdt();
        shootDialog(diffTitle, out.resolve("02m-diff-window.png"));
        // a Markdown file's two sides rendered, what changed shaded as in the texts
        loop.dispatch(new Intent.OpenChange(sampleRepo.toString(),
                new RepoStatus.FileChange("README.md", "", RepoStatus.Kind.MODIFIED), ChangeAsk.OPEN));
        final String readmeTitle = "README.md — compared with HEAD";
        if (await(loop, _ -> dialogShown(readmeTitle), 15_000) == null) {
            final List<String> titles = new ArrayList<>();
            SwingUtilities.invokeAndWait(() -> {
                for (final Window w : Window.getWindows()) {
                    if (w instanceof JDialog d && d.isVisible()) {
                        titles.add(d.getTitle());
                    }
                }
            });
            throw new IllegalStateException("no README comparison [dialogs=" + titles + ']');
        }
        flushEdt();
        clickInDialog(readmeTitle, "Show rendered");
        flushEdt();
        flushEdt();
        shootDialog(readmeTitle, out.resolve("02m3-diff-rendered.png"));
        loop.state().views().stream().filter(v -> v.spec() instanceof ViewSpec.Changes).findFirst()
                .ifPresent(v -> loop.dispatch(new Intent.CloseView(v.id())));
    }

    /** The lower panel's plot and terminal. */
    private static void plotAndTerminal(final StateLoop loop, final Path out) throws Exception {
        final long plotId = loop.state().views().stream().filter(v -> v.title().equals("delay")).findFirst()
                .orElseThrow().id();
        loop.dispatch(new Intent.SelectLowerTab(LowerTab.view(plotId)));
        tabInFront("lower", "delay");
        shoot(out.resolve("03-plot.png"));
        loop.dispatch(new Intent.SelectLowerTab(LowerTab.TERMINAL));
        // the shell's prompt: it comes once the user's shell has read its start files
        awaitInFrame(JediTermWidget.class, t -> !t.getTerminalTextBuffer().getScreenLines().isBlank());
        flushEdt();
        shoot(out.resolve("03b-terminal.png"));
    }

    /**
     * Waits until the pictures are read and the preview that asked first has been redrawn with them: its redraw is
     * queued on the event thread before these callbacks run.
     */
    private static void picturesRead(final Path... files) throws Exception {
        for (final Path file : files) {
            final CountDownLatch read = new CountDownLatch(1);
            if (LocalImages.current().picture(file, read::countDown) instanceof LocalImages.Picture.Pending
                    && !read.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("not read in 10 s [file=" + file + ']');
            }
        }
        SwingUtilities.invokeAndWait(() -> {
        });
        SwingUtilities.invokeAndWait(() -> {
        });
    }

    /** A Markdown report as Claude writes one, beside a PNG chart in images/ and an SVG diagram in img/. */
    private static Path reportWithPictures(final Path docs) throws IOException {
        final Path images = Files.createDirectories(docs.resolve("images"));
        final Path img = Files.createDirectories(docs.resolve("img"));
        final BufferedImage chart = new BufferedImage(520, 170, BufferedImage.TYPE_INT_RGB);
        final Graphics2D g = chart.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(0x2B2D30));
        g.fillRect(0, 0, 520, 170);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        final int[] p99 = {123, 114, 36, 29, 27};
        final String[] runs = {"base", "lock", "lane", "lane+", "final"};
        for (int i = 0; i < p99.length; i++) {
            g.setColor(i < 2 ? new Color(0xE06C75) : new Color(0x56B6C2));
            g.fillRoundRect(40 + i * 95, 140 - p99[i], 60, p99[i], 6, 6);
            g.setColor(new Color(0xBCBEC4));
            g.drawString(runs[i], 45 + i * 95, 160);
        }
        g.dispose();
        ImageIO.write(chart, "png", images.resolve("p99-latency.png").toFile());
        Files.writeString(img.resolve("write-path.svg"), """
                <svg xmlns="http://www.w3.org/2000/svg" width="460" height="120" viewBox="0 0 460 120" \
                font-family="Helvetica" font-size="15">
                  <defs><linearGradient id="g" x1="0" x2="1"><stop offset="0" stop-color="#4f7cff"/><stop offset="1" \
                stop-color="#9b5de5"/></linearGradient>
                    <marker id="a" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" \
                orient="auto"><path d="M0,0 L10,5 L0,10 z" fill="#888"/></marker></defs>
                  <rect x="10" y="35" width="110" height="50" rx="10" fill="url(#g)"/><text x="65" y="65" fill="white" \
                text-anchor="middle">EDT</text>
                  <rect x="175" y="35" width="110" height="50" rx="10" fill="url(#g)"/><text x="230" y="65" \
                fill="white" text-anchor="middle">store</text>
                  <rect x="340" y="35" width="110" height="50" rx="10" fill="url(#g)"/><text x="395" y="65" \
                fill="white" text-anchor="middle">file</text>
                  <line x1="120" y1="60" x2="172" y2="60" stroke="#888" stroke-width="2" marker-end="url(#a)"/>
                  <line x1="285" y1="60" x2="337" y2="60" stroke="#888" stroke-width="2" marker-end="url(#a)"/>
                  <text x="146" y="28" fill="#888" text-anchor="middle" font-size="12">edit</text><text x="311" y="28" \
                fill="#888" text-anchor="middle" font-size="12">write</text>
                </svg>
                """);
        return Files.writeString(docs.resolve("LANE-REPORT.md"), """
                # Lane report

                The lane took the p99 from 410 ms to 90 ms.

                ![p99 latency per run](images/p99-latency.png)

                The write path, as the store sees it:

                ![write path](img/write-path.svg)

                A picture that is not there: ![the old chart](images/old.png)
                """);
    }

    /**
     * Sample folders for the folder tabs, written as {@code folders.json} before the start: a scratchpad of two days
     * whose index is {@code INDEX.md}, a knowledge base with build output the tab leaves out, a memory whose
     * index leads it, a folder of skills and one of a plugin, so every folder icon shows, and a git repository with
     * changes; answers the repository.
     */
    private static Path sampleFolders(final Path home) throws Exception {
        final Path root = Files.createTempDirectory("comando-snapshot-files");
        final Path repo = sampleRepo(root.resolve("repo"));
        final Path pad = root.resolve("SCRATCHPAD");
        for (final String day : List.of("2026-10-15", "2026-10-16")) {
            final Path d = Files.createDirectories(pad.resolve(day));
            Files.writeString(d.resolve("INDEX.md"), "# " + day + "\n");
            Files.writeString(d.resolve("READ-01-LANE-REVIEW.md"), "# Lane review\n");
            Files.writeString(Files.createDirectories(d.resolve("work")).resolve("LANE-SPEC.md"), "# spec\n");
        }
        Files.writeString(pad.resolve("INDEX.md"), "# Scratchpad\n");
        final Path kb = root.resolve("KB");
        Files.writeString(Files.createDirectories(kb.resolve("architecture")).resolve("00_START_HERE.md"),
                "# Architecture\n");
        Files.writeString(Files.createDirectories(kb.resolve("build")).resolve("generated.html"), "x");
        Files.writeString(kb.resolve("00_START_HERE.md"), "# KB\n");
        final Path memory = root.resolve("MEMORY");
        Files.writeString(Files.createDirectories(memory.resolve("archive")).resolve("session_log_2026-09.md"),
                "# September\n");
        Files.writeString(memory.resolve("agent_ledger.md"), "# Agent ledger\n");
        Files.writeString(memory.resolve("MEMORY.md"), "# Memory\n");
        Files.writeString(Files.createDirectories(root.resolve("skills").resolve("reflect")).resolve("SKILL.md"),
                "# reflect\n");
        Files.writeString(Files.createDirectories(root.resolve("plugin").resolve("bin")).resolve("gradle-serial"),
                "#!/bin/sh\n");
        Files.writeString(home.resolve("folders.json"), Json.pretty(JsonFile.BINDER.toTree(List.of(
                new FolderRoot("Scratchpad", pad.toString(), "INDEX.md", List.of(), "scratchpad"),
                new FolderRoot("Memory", memory.toString(), "MEMORY.md", List.of(), "memory"),
                new FolderRoot("KB", kb.toString(), "00_START_HERE.md", List.of(), "knowledge"),
                new FolderRoot("Skills", root.resolve("skills").toString(), "", List.of(), "skills"),
                new FolderRoot("Plugin", root.resolve("plugin").toString(), "", List.of(), "plugin"),
                new FolderRoot("Notes", root.resolve("notes").toString(), "", List.of()),
                new FolderRoot("Repo", repo.toString(), "", List.of())))));
        return repo;
    }

    /** The filter field of the folder tab that shows in the visible window. */
    private static JTextField filesFilter() {
        for (final Frame f : Frame.getFrames()) {
            if (f instanceof JFrame jf && f.isVisible()) {
                final JTextField t = find(jf.getContentPane(), JTextField.class,
                        x -> "Filter files".equals(x.getAccessibleContext().getAccessibleName()) && x.isShowing());
                if (t != null) {
                    return t;
                }
            }
        }
        throw new IllegalStateException("no Files filter");
    }

    /** The visible window's list named {@code name}, or null. */
    private static JList<?> list(final String name) {
        for (final Frame f : Frame.getFrames()) {
            if (f instanceof JFrame jf && f.isVisible()) {
                final JList<?> l = find(jf.getContentPane(), JList.class,
                        (final JList<?> x) -> name.equals(x.getAccessibleContext().getAccessibleName()));
                if (l != null) {
                    return l;
                }
            }
        }
        return null;
    }

    /** Double-clicks a link to {@code href} in the shown preview whose text contains {@code shows}, as a user would. */
    private static void followLink(final String shows, final String href) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for (final Frame f : Frame.getFrames()) {
                if (f instanceof JFrame jf && f.isVisible()) {
                    final HtmlPane pane = find(jf.getContentPane(), HtmlPane.class,
                            x -> x.isShowing() && text(x).contains(shows));
                    if (pane != null) {
                        final MouseEvent click = new MouseEvent(pane, MouseEvent.MOUSE_CLICKED,
                                System.currentTimeMillis(), 0, 10, 10, 2, false,
                                MouseEvent.BUTTON1);
                        pane.fireHyperlinkUpdate(new HyperlinkEvent(pane, HyperlinkEvent.EventType.ACTIVATED, null,
                                href, null, click));
                        return;
                    }
                }
            }
            throw new IllegalStateException("no preview [shows=" + shows + ']');
        });
    }

    private static String text(final HtmlPane pane) {
        try {
            return pane.getDocument().getText(0, pane.getDocument().getLength());
        } catch (final BadLocationException _) {
            return "";
        }
    }

    /**
     * Whether every image under {@code view} has its pixels: Swing loads them on a thread of its own and draws a
     * placeholder until then.
     */
    private static boolean imagesLoaded(final HtmlPane pane, final View view) {
        if (view instanceof final ImageView image
                && (image.getImage() == null || !pane.prepareImage(image.getImage(), pane))) {
            return false;
        }
        return IntStream.range(0, view.getViewCount()).allMatch(i -> imagesLoaded(pane, view.getView(i)));
    }

    /** Waits until the pane named {@code pane} has the tab titled {@code title} in front, drawn from its state. */
    private static void tabInFront(final String pane, final String title) throws Exception {
        awaitInFrame(JTabbedPane.class, t -> pane.equals(t.getName()) && t.getSelectedIndex() >= 0
                && title.equals(t.getTitleAt(t.getSelectedIndex())));
        flushEdt();
    }

    /** The button that hides the sidebar: on screen while the sidebar is. */
    private static boolean hidesSidebar(final AbstractButton b) {
        return b.isShowing() && b.getToolTipText() != null && b.getToolTipText().startsWith("Hide the sidebar");
    }

    /**
     * Waits until the transcript in front shows the last block of {@code session}'s conversation and {@code complete}
     * holds for it, then for the scroll to the end that follows the layout.
     */
    private static void conversationShown(final App app, final String session, final Predicate<Block> complete)
            throws Exception {
        final Transcript blocks = app.transcripts().of(session);
        awaitInFrame(TranscriptCanvas.class, c -> {
            final int last = blocks.size() - 1;
            return last >= 0 && complete.test(blocks.get(last)) && c.blockAt(last) == blocks.get(last);
        });
        flushEdt();
        flushEdt();
    }

    /** A Gradle run in its console, in a build of its own whose wrapper only prints, so the shot needs no project. */
    private static void tools(final StateLoop loop, final Path out) throws Exception {
        final Path build = Files.createTempDirectory("comando-snapshot-build");
        final Path gradlew = Files.writeString(build.resolve("gradlew"),
                "#!/bin/sh\necho \"> Task :help\"\necho\necho \"BUILD SUCCESSFUL in 1s\"\n");
        Files.setPosixFilePermissions(gradlew, PosixFilePermissions.fromString("rwxr-xr-x"));
        loop.dispatch(new Intent.SaveSession("", SessionSpec.fresh("build", build.toString())));
        loop.dispatch(new Intent.BindSession(loop.state().focused(), "build"));
        loop.dispatch(new Intent.RunGradle(null, "help --quiet"));
        expect(loop, "the Gradle run's end",
                st -> st.views().stream().anyMatch(v -> v.spec() instanceof ViewSpec.Console c
                && c.command().startsWith("gradle") && c.state() != ViewSpec.RunState.RUNNING), 120_000);
        awaitInFrame(RSyntaxTextArea.class, a -> a.getText().contains("BUILD SUCCESSFUL"));
        flushEdt();
        shoot(out.resolve("08-gradle.png"));
    }

    /** A stored conversation shown in the transcript, scrolled to its end, then a find. */
    private static void storedConversation(final App app, final Path out, final String claudeSessionId)
            throws Exception {
        final StateLoop loop = app.loop();
        loop.dispatch(new Intent.SaveSession("",
                SessionSpec.imported("history", System.getProperty("user.home"), claudeSessionId)));
        loop.dispatch(new Intent.BindSession(loop.state().focused(), "history"));
        loop.dispatch(new Intent.SelectLowerTab(LowerTab.SESSION));
        // the note the load ends with
        conversationShown(app, "history",
                b -> b instanceof final Block.Note n && n.text().startsWith("Stored conversation "));
        shoot(out.resolve("05-stored-conversation.png"));
    }

    /** A real turn: Claude places a table through comando's MCP tool; every approval is allowed. */
    private static void liveSession(final App app, final Path out) throws Exception {
        final StateLoop loop = app.loop();
        loop.addListener((prev, next) -> {
            for (final Approval a : next.approvals()) {
                if (prev.approval(a.id()).isEmpty()) {
                    System.out.println("approving " + a.toolName() + ": " + a.summary());
                    loop.dispatch(new Intent.ApprovalAnswered(a.id(), ApprovalDecision.allowOnce()));
                }
            }
        });
        // the pictures before this one leave a document's panel focused, which has no session to answer a prompt
        final PanelId panel = loop.state().homePanel("comando").orElseThrow().id();
        loop.dispatch(new Intent.FocusPanel(panel));
        expect(loop, "the session's panel in front", st -> st.focused().equals(panel), 10_000);
        loop.dispatch(new Intent.RunText(panel,
                "Call the mcp__comando__ui_show_table tool once to show a table titled 'squares' with columns n and "
                        + "square for n = 1..5. "
                        + "Then reply with the single word DONE.", Target.CLAUDE));
        expect(loop, "the squares view Claude places",
                st -> st.views().stream().anyMatch(v -> v.title().equals("squares")), 120_000);
        expect(loop, "the turn's end", st -> st.session("comando").map(x -> !x.isBusy()).orElse(false), 120_000);
        loop.dispatch(new Intent.SelectLowerTab(LowerTab.SESSION));
        conversationShown(app, "comando", _ -> true);
        shoot(out.resolve("04-live-session.png"));
        loop.dispatch(new Intent.StopSession("comando"));
        await(loop, st -> st.session("comando").map(x -> x.status() == Status.CLOSED).orElse(true), 15_000);
    }

    /**
     * Waits for what the next picture shows, named {@code what}; a picture without it would pass for a good one. The
     * callers' 5 to 15 s are a choice, not measured: a whole run takes 30 s, so what is missing then does not come.
     */
    private static void expect(
            final StateLoop loop,
            final String what,
            final Predicate<AppState> done,
            final long millis
    ) {
        if (await(loop, done, millis) == null) {
            throw new IllegalStateException("not shown [what=" + what + ", waitedMillis=" + millis + ']');
        }
    }

    private static boolean click(final JMenu menu, final String[] path, final int depth) {
        for (final Component c : menu.getMenuComponents()) {
            if (c instanceof JMenuItem mi && path[depth].equals(mi.getText())) {
                if (depth == path.length - 1) {
                    mi.doClick();
                    return true;
                }
                return mi instanceof JMenu sub && click(sub, path, depth + 1);
            }
        }
        return false;
    }
}
