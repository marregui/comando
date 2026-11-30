package dev.marregui.comando.ui.panels;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Graphics;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.swing.DefaultListModel;
import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.AncestorEvent;
import javax.swing.event.AncestorListener;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.icon.IconMenus;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.layout.EmptyText;
import dev.marregui.comando.ui.kit.theme.SidebarLook;
import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * The IntelliJ tab: the IntelliJ windows comando's sessions opened, one row each, from the moment the window opens
 * until it closes. A session's code-reading hook, or this tab's Open, records the project it opens as a file under
 * {@link #OPENINGS}; a row lives while IntelliJ lists that project as open, and its record goes when the window
 * closes. Windows opened outside comando have no record and no row. A double click brings the window forward; the
 * state icon closes it; the row menu opens or closes every selected row.
 */
final class IdeaTab {

    /** Where the code-reading hook records the projects it opens, one file per project holding its path. */
    static final Path OPENINGS = Path.of("/tmp/code-intel");

    private static final System.Logger LOG = System.getLogger(IdeaTab.class.getName());

    /** How often the open windows are read while the tab shows: a window closed in IntelliJ leaves within it. */
    private static final int LOOK_MILLIS = 3_000;

    /**
     * How long a recorded project may take to open before its record counts as dead: longer than the code-reading
     * hook's ten minutes without a second launch, so a record never goes while IntelliJ still starts.
     */
    private static final Duration OPENING_GRACE = Duration.ofMinutes(11);

    /** The bound on one launcher or AppleScript run. */
    private static final Duration RUN_BOUND = Duration.ofSeconds(15);

    /** A ticket a branch names: letters, a dash, digits (EDG-1261, edg-1388). */
    private static final Pattern TICKET = Pattern.compile("(?i)\\b([a-z]{2,10}-\\d{2,})\\b");

    private final DefaultListModel<Project> model = new DefaultListModel<>();

    private final Row row = new Row();

    private final JList<Project> list = new JList<>(model) {
        @Override
        public String getToolTipText(final MouseEvent e) {
            final int i = locationToIndex(e.getPoint());
            if (i < 0 || !getCellBounds(i, i).contains(e.getPoint())) {
                return null;
            }
            final Rectangle cell = getCellBounds(i, i);
            layOut(i);
            return row.iconTip(cell, e.getPoint()).orElse(getModel().getElementAt(i).root().toString());
        }

        @Override
        protected void paintComponent(final Graphics g) {
            super.paintComponent(g);
            for (final int i : getSelectedIndices()) {
                final Rectangle r = getCellBounds(i, i);
                if (r != null) {
                    SidebarLook.bar(g, r);
                }
            }
        }
    };

    private final JPanel component = new JPanel(new BorderLayout());

    private final AtomicBoolean asking = new AtomicBoolean();

    private final Timer look = new Timer(LOOK_MILLIS, _ -> look());

    /** The window's card, which a row's ⓘ shows. */
    private final Supplier<SessionsSidebar.Cards> cards;

    /** Each shown project's branch, read with the windows off the EDT; written there, read on the EDT. */
    private volatile Map<Path, String> branches = Map.of();

    /** The sessions, as the last render gave them; EDT only. */
    private AppState state;

    /** The row the pointer is over, drawn with its ⓘ; -1 for none. EDT only. */
    private int hovered = -1;

    IdeaTab(final Supplier<SessionsSidebar.Cards> cards) {
        this.cards = cards;
        list.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        list.setToolTipText("");
        list.setCellRenderer((ListCellRenderer<Project>) (l, p, i, selected, focused) -> {
            row.show(p, branches.getOrDefault(p.root(), ""), sessionsIn(p).size(), l.getBackground(),
                    l.getForeground());
            row.hovered(i == hovered);
            return row;
        });
        SidebarLook.list(list);
        list.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(final MouseEvent e) {
                final int i = list.locationToIndex(e.getPoint());
                if (i < 0 || !list.getCellBounds(i, i).contains(e.getPoint()) || !SwingUtilities.isLeftMouseButton(e)) {
                    return;
                }
                final Project p = model.get(i);
                layOut(i);
                row.hovered(true);
                if (row.onInfo(list.getCellBounds(i, i), e.getPoint())) {
                    showCard(i);
                } else if (row.onIcon(list.getCellBounds(i, i), e.getPoint())) {
                    close(List.of(p));
                } else if (e.getClickCount() == 2) {
                    cards.get().left();
                    open(List.of(p));
                }
            }

            @Override
            public void mousePressed(final MouseEvent e) {
                popup(e);
            }

            @Override
            public void mouseReleased(final MouseEvent e) {
                popup(e);
            }

            @Override
            public void mouseExited(final MouseEvent e) {
                hover(-1);
                cards.get().left();
            }
        });
        list.addMouseMotionListener(new MouseAdapter() {
            @Override
            public void mouseMoved(final MouseEvent e) {
                final int i = list.locationToIndex(e.getPoint());
                final boolean on = i >= 0 && list.getCellBounds(i, i).contains(e.getPoint());
                hover(on ? i : -1);
                boolean control = false;
                if (on) {
                    layOut(i);
                    row.hovered(true);
                    control = row.onInfo(list.getCellBounds(i, i), e.getPoint())
                            || row.onIcon(list.getCellBounds(i, i), e.getPoint());
                }
                list.setCursor(control ? Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) : null);
            }
        });
        final JScrollPane scroll = new JScrollPane(EmptyText.over(list,
                "No IntelliJ windows opened from comando. A session's code read opens one."));
        SidebarLook.ground(scroll);
        SidebarLook.ground(component);
        component.add(scroll, BorderLayout.CENTER);
        component.addAncestorListener(new AncestorListener() {
            @Override
            public void ancestorAdded(final AncestorEvent e) {
                look();
                look.start();
            }

            @Override
            public void ancestorRemoved(final AncestorEvent e) {
                look.stop();
            }

            @Override
            public void ancestorMoved(final AncestorEvent e) {
            }
        });
    }

    JComponent component() {
        return component;
    }

    /** The sessions changed: the rows' marks follow them; an open card keeps what it showed when it opened. */
    void render(final AppState s) {
        state = s;
        list.repaint();
    }

    /** The rows shown, for tests. */
    List<Project> rows() {
        final List<Project> rows = new ArrayList<>();
        for (int i = 0; i < model.size(); i++) {
            rows.add(model.get(i));
        }
        return rows;
    }

    /** Reads the open windows off the EDT and shows them; one read at a time. */
    void look() {
        if (!asking.compareAndSet(false, true)) {
            return;
        }
        UiErrands.start("intellij-look", () -> {
            try {
                final List<Project> found = read(OPENINGS, recentProjects());
                final Map<Path, String> read = new TreeMap<>();
                for (final Project p : found) {
                    read.put(p.root(), branch(p.root()));
                }
                branches = Map.copyOf(read);
                SwingUtilities.invokeLater(() -> show(found));
            } finally {
                asking.set(false);
            }
        });
    }

    /**
     * The projects recorded under {@code openings} that IntelliJ's {@code recent} file lists as open, by name; a record
     * whose project is not open and is older than {@link #OPENING_GRACE} is deleted: its window closed.
     */
    static List<Project> read(final Path openings, final Path recent) {
        final Set<Path> open = openProjects(recent);
        final List<Project> found = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(openings, "*.opening")) {
            for (final Path file : files) {
                final String text = Mapped.text(file).strip();
                if (text.isEmpty()) {
                    continue;
                }
                final Path root = Path.of(text).toAbsolutePath().normalize();
                if (open.contains(root)) {
                    found.add(new Project(root, name(root)));
                } else if (Files.getLastModifiedTime(file).toMillis()
                        < System.currentTimeMillis() - OPENING_GRACE.toMillis()) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "cannot read the IntelliJ openings [cause=" + e.getMessage() + ']');
        }
        found.sort(Comparator.comparing(Project::name, String.CASE_INSENSITIVE_ORDER));
        return found;
    }

    /** The name IntelliJ shows for {@code root}: its {@code .idea/.name}, else the folder's name. */
    static String name(final Path root) {
        try {
            final String name = Mapped.text(root.resolve(".idea/.name")).strip();
            if (!name.isEmpty()) {
                return name;
            }
        } catch (final IOException e) {
            // no name file: IntelliJ shows the folder's name
        }
        return root.getFileName() == null ? root.toString() : root.getFileName().toString();
    }

    /** The project roots {@code recent} marks {@code opened="true"}; none when it cannot be read. */
    static Set<Path> openProjects(final Path recent) {
        final Set<Path> open = new HashSet<>();
        if (!Files.isRegularFile(recent)) {
            return open;
        }
        try (ByteArrayInputStream in = new ByteArrayInputStream(Mapped.bytes(recent))) {
            final DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            final NodeList entries = f.newDocumentBuilder().parse(in).getElementsByTagName("entry");
            final String home = System.getProperty("user.home");
            for (int i = 0; i < entries.getLength(); i++) {
                final Element entry = (Element) entries.item(i);
                final NodeList metas = entry.getElementsByTagName("RecentProjectMetaInfo");
                if (metas.getLength() > 0 && "true".equals(((Element) metas.item(0)).getAttribute("opened"))) {
                    final String key = entry.getAttribute("key").replace("$USER_HOME$", home);
                    open.add(Path.of(key).toAbsolutePath().normalize());
                }
            }
        } catch (final IOException | ParserConfigurationException | SAXException e) {
            LOG.log(System.Logger.Level.DEBUG, "cannot read IntelliJ's recent projects [cause=" + e.getMessage() + ']');
        }
        return open;
    }

    /** Brings each project's window forward through IntelliJ's launcher, opening it when closed, and records it. */
    void open(final List<Project> projects) {
        final List<Project> chosen = List.copyOf(projects);
        UiErrands.start("intellij-open", () -> {
            for (final Project p : chosen) {
                record(OPENINGS, p.root());
                run(List.of(launcher(), p.root().toString()));
            }
            SwingUtilities.invokeLater(this::look);
        });
    }

    /** Closes each project's window: System Events clicks the close button of each window its name starts. */
    void close(final List<Project> projects) {
        final StringBuilder script = new StringBuilder("tell application \"System Events\" to tell "
                + "(first process whose bundle identifier is \"com.jetbrains.intellij\")\n");
        for (final Project p : projects) {
            // a name is a file in the repository: no character of it may end the AppleScript string
            final String n = p.name().replaceAll("\\p{Cntrl}", " ").replace("\\", "\\\\")
                    .replace("\"", "\\\"");
            script.append("repeat with w in (windows whose name is \"").append(n).append("\" or name starts with \"")
                    .append(n).append(" – \")\n")
                    .append("click (first button of w whose subrole is \"AXCloseButton\")\nend repeat\n");
        }
        script.append("end tell");
        UiErrands.start("intellij-close", () -> {
            run(List.of("osascript", "-e", script.toString()));
            SwingUtilities.invokeLater(this::look);
        });
    }

    /** Writes {@code root} to its record under {@code openings}, named as the code-reading hook names it. */
    static void record(final Path openings, final Path root) {
        try {
            Files.createDirectories(openings);
            final byte[] sha = MessageDigest.getInstance("SHA-1")
                    .digest(root.toString().getBytes(StandardCharsets.UTF_8));
            Files.writeString(openings.resolve(HexFormat.of().formatHex(sha) + ".opening"), root.toString(),
                    StandardCharsets.UTF_8);
        } catch (final IOException | NoSuchAlgorithmException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "cannot record the IntelliJ opening [root=" + root + ", cause=" + e.getMessage() + ']');
        }
    }

    /** The sessions that work in {@code p}: the repository they write to, one they wrote to, or their folder. */
    List<SessionState> sessionsIn(final Project p) {
        final List<SessionState> in = new ArrayList<>();
        if (state == null) {
            return in;
        }
        final Path root = p.root().toAbsolutePath().normalize();
        for (final SessionState s : state.sessions()) {
            if (within(root, s.subject().repository()) || s.subject().others().stream().anyMatch(o -> within(root, o))
                    || within(root, String.valueOf(s.spec().workDir()))) {
                in.add(s);
            }
        }
        return in;
    }

    /** The tickets of {@code p}: the one its branch names, then those of the sessions in it. */
    Set<String> tickets(final Project p, final String branch) {
        final Set<String> tickets = new LinkedHashSet<>();
        final Matcher m = TICKET.matcher(branch);
        if (m.find()) {
            tickets.add(m.group(1).toUpperCase(Locale.ROOT));
        }
        for (final SessionState s : sessionsIn(p)) {
            if (!s.subject().ticket().isEmpty()) {
                tickets.add(s.subject().ticket());
            }
        }
        return tickets;
    }

    /** {@code root}'s branch from its {@code .git/HEAD}: the branch's name, or a detached commit's first 9 digits. */
    static String branch(final Path root) {
        try {
            Path git = root.resolve(".git");
            if (Files.isRegularFile(git)) {
                // a linked checkout's .git is a file naming its git folder: "gitdir: <path>"
                final String pointer = Mapped.text(git).strip();
                git = pointer.startsWith("gitdir: ") ? root.resolve(pointer.substring("gitdir: ".length())) : git;
            }
            final String head = Mapped.text(git.resolve("HEAD")).strip();
            if (head.startsWith("ref: refs/heads/")) {
                return head.substring("ref: refs/heads/".length());
            }
            return head.length() > 9 ? head.substring(0, 9) : head;
        } catch (final IOException _) {
            return "";
        }
    }

    /** The working tree's state from {@code git status --porcelain}'s output: clean, or how many files changed. */
    static String changes(final String porcelain) {
        final long changed = porcelain.lines().filter(l -> !l.isBlank()).count();
        return changed == 0 ? "clean" : changed + (changed == 1 ? " file" : " files") + " changed";
    }

    /**
     * What {@code command} prints, within the run bound; empty when it cannot start, fails or times out. The output
     * goes to a file, not a pipe, so neither a hung command nor a long output can hold the caller past the bound.
     */
    private static Optional<String> output(final List<String> command) {
        Path out = null;
        try {
            out = Files.createTempFile("comando-intellij-", ".out");
            final Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile())
                    .start();
            p.getOutputStream().close();
            if (!p.waitFor(RUN_BOUND.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                LOG.log(System.Logger.Level.WARNING, "git timed out [command=" + String.join(" ", command) + ']');
                return Optional.empty();
            }
            if (p.exitValue() != 0) {
                LOG.log(System.Logger.Level.WARNING,
                        "git failed [command=" + String.join(" ", command) + ", exit=" + p.exitValue() + ']');
                return Optional.empty();
            }
            return Optional.of(Mapped.text(out));
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "git failed [command=" + String.join(" ", command) + ", cause=" + e.getMessage() + ']');
            return Optional.empty();
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } finally {
            forget(out);
        }
    }

    private static void forget(final Path file) {
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (final IOException e) {
                LOG.log(System.Logger.Level.DEBUG, "cannot delete git output [file=" + file + ']', e);
            }
        }
    }

    /** Whether {@code dir} is {@code root} or a folder inside it; a blank or malformed {@code dir} is not. */
    private static boolean within(final Path root, final String dir) {
        if (dir == null || dir.isBlank() || "null".equals(dir)) {
            return false;
        }
        try {
            return Path.of(dir).toAbsolutePath().normalize().startsWith(root);
        } catch (final InvalidPathException _) {
            return false;
        }
    }

    private static String doing(final SessionState s) {
        if (s.isBusy()) {
            return "working";
        }
        return s.status().isUsable() ? "idle" : "stopped";
    }

    private static String tilde(final Path p) {
        final String home = System.getProperty("user.home");
        final String s = p.toString();
        return s.startsWith(home + "/") ? "~" + s.substring(home.length()) : s;
    }

    /** IntelliJ's recent-projects file, the one changed last; an empty path when there is none. */
    private static Path recentProjects() {
        final Path jetbrains = Path.of(System.getProperty("user.home"), "Library/Application Support/JetBrains");
        try (Stream<Path> dirs = Files.list(jetbrains)) {
            return dirs.filter(d -> d.getFileName().toString().startsWith("IntelliJIdea"))
                    .map(d -> d.resolve("options/recentProjects.xml"))
                    .filter(Files::isRegularFile)
                    .max(Comparator.comparing(IdeaTab::modified))
                    .orElse(Path.of(""));
        } catch (final IOException e) {
            return Path.of("");
        }
    }

    private static long modified(final Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (final IOException e) {
            return 0;
        }
    }

    private static String launcher() {
        return Path.of(System.getProperty("user.home"), "Library/Application Support/JetBrains/Toolbox/scripts/idea")
                .toString();
    }

    private static void run(final List<String> command) {
        try {
            final Process p = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            p.getOutputStream().close();
            if (!p.waitFor(RUN_BOUND.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                LOG.log(System.Logger.Level.WARNING,
                        "IntelliJ command timed out [command=" + command.getFirst() + ']');
            } else if (p.exitValue() != 0) {
                LOG.log(System.Logger.Level.WARNING,
                        "IntelliJ command failed [command=" + command.getFirst() + ", exit=" + p.exitValue() + ']');
            }
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "IntelliJ command failed [command=" + command.getFirst() + ", cause=" + e.getMessage() + ']');
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Shows row {@code i}'s card: its branch, tickets, folder and sessions; git fills the rest. */
    private void showCard(final int i) {
        final Project p = model.get(i);
        final String key = "intellij:" + p.root();
        final String branch = branches.getOrDefault(p.root(), "");
        cards.get().showFacts(key, p.name(), facts(p, branch, "reading…", "reading…"), "Sessions", sessionText(p),
                list, list.getCellBounds(i, i), Math.max(0, row.getPreferredSize().width - 24));
        UiErrands.start("intellij-card", () -> {
            final String root = p.root().toString();
            final String last = output(List.of("git", "-C", root, "log", "-1", "--format=%s · %cr"))
                    .map(o -> o.isBlank() ? "none" : o.strip()).orElse("unavailable");
            final String changes = output(List.of("git", "--no-optional-locks", "-C", root, "status", "--porcelain"))
                    .map(IdeaTab::changes).orElse("unavailable");
            SwingUtilities.invokeLater(() -> {
                if (cards.get().showing(key)) {
                    cards.get().updateFacts(key, p.name(), facts(p, branch, last, changes), "Sessions",
                            sessionText(p));
                }
            });
        });
    }

    private List<Map.Entry<String, String>> facts(final Project p, final String branch, final String last,
                                                  final String changes) {
        final List<Map.Entry<String, String>> facts = new ArrayList<>();
        facts.add(Map.entry("Branch", branch.isEmpty() ? "unknown" : branch));
        final Set<String> tickets = tickets(p, branch);
        if (!tickets.isEmpty()) {
            facts.add(Map.entry(tickets.size() == 1 ? "Ticket" : "Tickets", String.join(", ", tickets)));
        }
        facts.add(Map.entry("Last commit", last));
        facts.add(Map.entry("Working tree", changes));
        facts.add(Map.entry("Folder", tilde(p.root())));
        facts.add(Map.entry("Window", "open in IntelliJ; double-click the row to bring it forward"));
        return facts;
    }

    /** One line per session in {@code p}: its name, what it does now, and its ticket. */
    private String sessionText(final Project p) {
        final List<SessionState> in = sessionsIn(p);
        if (in.isEmpty()) {
            return "No comando session works here now.";
        }
        final StringBuilder sb = new StringBuilder();
        for (final SessionState s : in) {
            sb.append(s.name()).append(", ").append(doing(s));
            if (!s.subject().ticket().isEmpty()) {
                sb.append(" · ").append(s.subject().ticket());
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private void hover(final int i) {
        if (i != hovered) {
            hovered = i;
            list.repaint();
        }
    }

    private void layOut(final int i) {
        final Project p = model.get(i);
        row.show(p, branches.getOrDefault(p.root(), ""), sessionsIn(p).size(), list.getBackground(),
                list.getForeground());
    }

    private void popup(final MouseEvent e) {
        if (!e.isPopupTrigger()) {
            return;
        }
        final int i = list.locationToIndex(e.getPoint());
        if (i < 0 || !list.getCellBounds(i, i).contains(e.getPoint())) {
            return;
        }
        if (!list.isSelectedIndex(i)) {
            list.setSelectedIndex(i);
        }
        final List<Project> chosen = list.getSelectedValuesList();
        final String count = chosen.size() > 1 ? " " + chosen.size() + " windows" : "";
        final JPopupMenu menu = new JPopupMenu();
        menu.add(IconMenus.item("Open" + count, "open-file", () -> open(chosen)));
        menu.add(IconMenus.item("Close" + count, "close", () -> close(chosen)));
        menu.show(e.getComponent(), e.getX(), e.getY());
    }

    private void show(final List<Project> found) {
        final Set<Path> selected = new HashSet<>();
        for (final Project p : list.getSelectedValuesList()) {
            selected.add(p.root());
        }
        if (!rows().equals(found)) {
            model.clear();
            found.forEach(model::addElement);
        }
        for (int i = 0; i < model.size(); i++) {
            if (selected.contains(model.get(i).root())) {
                list.addSelectionInterval(i, i);
            }
        }
    }

    /** An open IntelliJ window comando opened: its project root and the name IntelliJ shows. */
    record Project(Path root, String name) {
    }

    /** One window's row: the IntelliJ glyph, which a click closes the window by, and the project's name. */
    static final class Row extends IconRow {
        Row show(final Project p, final String branch, final int sessions, final Color background,
                 final Color foreground) {
            setOpaque(true);
            setBackground(background);
            final Color dim = Theme.MUTED;
            final List<Mark> marks = new ArrayList<>();
            final Matcher m = TICKET.matcher(branch);
            if (m.find()) {
                marks.add(new Mark(m.group(1).toUpperCase(Locale.ROOT), Theme.tint().body));
            } else if (!branch.isEmpty()) {
                marks.add(new Mark(branch.substring(branch.lastIndexOf('/') + 1), dim));
            }
            if (sessions > 0) {
                marks.add(new Mark("· " + sessions + (sessions == 1 ? " session" : " sessions"), dim));
            }
            title(new Title(p.name(), null, marks), foreground);
            power.setIcon(Icons.get("code"));
            power.setToolTipText("Open in IntelliJ; click to close the window");
            return this;
        }
    }
}
