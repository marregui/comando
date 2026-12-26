package dev.marregui.comando.ui.widgets.terminal;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Font;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.KeyStroke;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

import com.jediterm.core.compatibility.Point;
import com.jediterm.terminal.StyledTextConsumer;
import com.jediterm.terminal.SubstringFinder;
import com.jediterm.terminal.TerminalColor;
import com.jediterm.terminal.TextStyle;
import com.jediterm.terminal.emulator.ColorPalette;
import com.jediterm.terminal.model.CharBuffer;
import com.jediterm.terminal.model.StyleState;
import com.jediterm.terminal.model.SubCharBuffer;
import com.jediterm.terminal.model.TerminalTextBuffer;
import com.jediterm.terminal.ui.JediTermWidget;
import com.jediterm.terminal.ui.TerminalActionPresentation;
import com.jediterm.terminal.ui.TerminalActionProvider;
import com.jediterm.terminal.ui.TerminalPanel;
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider;
import com.jediterm.terminal.ui.settings.SettingsProvider;
import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.loop.Processes;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.port.TerminalPort;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.ui.contract.capability.Capabilities;
import dev.marregui.comando.ui.contract.capability.Searchable;
import dev.marregui.comando.ui.contract.capability.Zoomable;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.desktop.Platform;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.theme.SidebarLook;
import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * A terminal: the user's login shell on a pseudo-terminal, shown by JediTerm. For what Claude does not
 * do: interactive logins, git by hand, ssh. The shell starts on the first {@link #start}; until then the
 * area says where it will open and a click starts it. When it exits, a bar offers a restart in the current
 * directory: with a {@linkplain #setDirectorySource directory source}, the one the source names when the bar
 * shows and when Restart is clicked. Text sent to a shell that has just started waits until the shell is
 * ready; text still waiting when the shell is closed is dropped.
 */
public final class TerminalWidget implements Zoomable, Searchable {

    /** The job reported when {@code ps} cannot say what the shell runs: closing asks rather than kills unseen. */
    public static final String UNCHECKED_JOB = "a program comando could not check";
    /**
     * The modifiers {@link #keepsKey} reads: a key the shell keeps has Ctrl alone among them, or ⌘ alone for ⌘K on
     * macOS.
     */
    static final int MODIFIERS = InputEvent.SHIFT_DOWN_MASK | InputEvent.CTRL_DOWN_MASK | InputEvent.ALT_DOWN_MASK
            | InputEvent.META_DOWN_MASK | InputEvent.ALT_GRAPH_DOWN_MASK;
    /** Longest job description kept, so a question that names it stays one line. */
    static final int JOB_CHARS = 60;
    private static final System.Logger LOG = System.getLogger(TerminalWidget.class.getName());
    /** How often a closed gate is looked at. Chosen, not measured: a quarter of the silence that opens it. */
    private static final int GATE_POLL_MILLIS = 50;
    /** The icon of each item of JediTerm's menu, by the names its settings give them; another gets the terminal's. */
    private static final Map<String, String> MENU_ICONS = Map.of(
            "Open as URL", "browser",
            "Copy", "copy",
            "Paste", "paste",
            "Select All", "select-all",
            "Clear Buffer", "clear",
            "Find", "search");
    /**
     * How long a closed panel's shell and the processes it started have to end after the SIGTERM before they are
     * killed. Unmeasured, a choice: the same grace as a Claude Code session's ({@code ClaudeAdapter}).
     */
    private static final long KILL_GRACE_MILLIS = 2_000;
    /** Names of shells: a pty whose process carries another name was replaced by a program ({@code exec ssh host}). */
    private static final Set<String> SHELLS = Set.of("sh", "bash", "zsh", "fish", "dash", "ksh", "mksh",
            "tcsh", "csh", "nu", "xonsh", "elvish", "pwsh", "login");
    /** What runs a script named after it: a shell or a language's interpreter. */
    private static final Set<String> INTERPRETERS = Set.of("sh", "bash", "zsh", "dash", "ksh", "fish",
            "python", "python3", "perl", "ruby", "node");
    /** The most of {@code ps}'s output read: every process of a busy machine with long command lines. */
    private static final int PS_MAX_OUT = 4 << 20;
    /**
     * The terminal's sixteen colours, read from {@code Theme.content()} at each lookup; indices past 15, the 256-colour
     * cube and greys, are xterm's.
     */
    private static final ColorPalette PALETTE = new ColorPalette() {
        @Override
        protected com.jediterm.core.Color getForegroundByColorIndex(final int i) {
            return core(Theme.content().ansi(i));
        }

        @Override
        protected com.jediterm.core.Color getBackgroundByColorIndex(final int i) {
            return core(Theme.content().ansi(i));
        }

        private static com.jediterm.core.Color core(final Color c) {
            return new com.jediterm.core.Color(c.getRGB() & 0xFFFFFF);
        }
    };

    private final JPanel root = new JPanel(new BorderLayout());
    private final JPanel exitedBar = new JPanel(new BorderLayout(Theme.GAP, 0));
    private final JLabel exitedLabel = Plain.only(new JLabel());
    private final JButton restartButton = Plain.only(new JButton());
    private final JLabel empty = Plain.only(new JLabel());
    private final InputGate gate = new InputGate(this::write);
    /** Numbers the output in lines across this terminal's shells, for agents that read it (record 148). */
    private final LineLedger ledger = new LineLedger();
    private final Timer gatePoll = new Timer(GATE_POLL_MILLIS, _ -> pollGate());
    private final List<String> command;

    private Path directory;
    private Supplier<Path> directorySource;
    private Term term;
    /** Written on the EDT by start and close; read there and, by the agents' reads, on other threads. */
    private volatile Pty pty;
    private float fontSize = Theme.mono().getSize2D();
    private String findText = "";
    /**
     * Set on any change of the buffer, by the thread that changes it (the emulator's); cleared and read on the EDT, by
     * a find that searches it again.
     */
    private volatile boolean bufferChanged;

    public TerminalWidget(final Path directory) {
        this(directory, Pty.loginShell());
    }

    /** A terminal running {@code command} instead of the login shell. */
    public TerminalWidget(final Path directory, final List<String> command) {
        this.directory = directory;
        this.command = List.copyOf(command);
        exitedBar.setBorder(BorderFactory.createEmptyBorder(4, Theme.PAD, 4, Theme.PAD));
        restartButton.addActionListener(_ -> restart());
        exitedLabel.setForeground(Theme.MUTED);
        exitedBar.add(exitedLabel, BorderLayout.CENTER);
        exitedBar.add(restartButton, BorderLayout.EAST);
        exitedBar.setVisible(false);
        root.add(exitedBar, BorderLayout.NORTH);
        empty.setHorizontalAlignment(SwingConstants.CENTER);
        empty.setForeground(Theme.MUTED);
        empty.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        empty.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(final MouseEvent e) {
                start();
                focus();
            }
        });
        root.add(empty, BorderLayout.CENTER);
        gatePoll.setRepeats(true);
        showDirectory();
        Capabilities.mark(root, this);
    }

    /**
     * True when {@code key}, pressed in {@code c}, belongs to the shell of a terminal that holds {@code c}: Ctrl alone
     * with a letter, {@code [}, {@code \}, {@code ]} or space, the control characters a shell reads. On macOS no
     * command uses them; elsewhere Ctrl is ⌘'s key, and in a terminal the shell keeps it, as it keeps ⌃ on macOS. On
     * macOS the terminal also keeps ⌘K, its Clear Buffer, as macOS terminals do.
     */
    public static boolean keepsKey(final Component c, final KeyStroke key) {
        final boolean inTerminal = c != null
                && (c instanceof JediTermWidget || SwingUtilities.getAncestorOfClass(JediTermWidget.class, c) != null);
        final int code = key.getKeyCode();
        if ((key.getModifiers() & MODIFIERS) == InputEvent.META_DOWN_MASK && code == KeyEvent.VK_K
                && Platform.isMac()) {
            return inTerminal;
        }
        if ((key.getModifiers() & MODIFIERS) != InputEvent.CTRL_DOWN_MASK) {
            return false;
        }
        final boolean control = code >= KeyEvent.VK_A && code <= KeyEvent.VK_Z || code == KeyEvent.VK_OPEN_BRACKET
                || code == KeyEvent.VK_BACK_SLASH || code == KeyEvent.VK_CLOSE_BRACKET || code == KeyEvent.VK_SPACE;
        return control && inTerminal;
    }

    /** Loads the pseudo-terminal's native code ahead of the first terminal; call off the EDT. */
    public static void preload() {
        Pty.preload();
    }

    /**
     * The job each shell runs in front, by key, for the shells that run one: the checks run together on forks, at most
     * {@code boundMillis} in all, and a shell not answered by then, or whose process id is unknown, counts as running
     * {@link #UNCHECKED_JOB}, so a question asks rather than ending a program unseen. Not on the EDT: each check runs
     * {@code ps}.
     */
    public static <K> Map<K, String> foregroundJobs(final Map<K, Shell> shells, final long boundMillis) {
        return foregroundJobs(shells, boundMillis, TerminalWidget::ps);
    }

    public JComponent component() {
        return root;
    }

    public boolean isStarted() {
        return term != null;
    }

    public boolean isRunning() {
        return pty != null && pty.process().isAlive();
    }

    /** Starts the shell when it is not running; on the EDT. */
    public void start() {
        if (isRunning()) {
            return;
        }
        removeTerm();
        Pty started;
        try {
            started = Pty.start(command, directory, 120, 30);
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot start a shell [directory=" + directory + ']', e);
            exitedLabel.setText("Cannot start a shell in " + Labels.shortPath(directory.toString()) + ": "
                    + e.getMessage());
            restartButton.setText("Try again");
            exitedBar.setVisible(true);
            root.revalidate();
            return;
        }
        pty = started;
        final Settings settings = new Settings(() -> fontSize);
        term = new Term(settings);
        ledger.attach(term.getTerminalTextBuffer(), term.getTerminal(), settings.getBufferMaxLinesCount());
        // the palette is read at each paint; another tint or ground repaints it (record 101)
        final Term shown = term;
        SidebarLook.whileShown(shown, shown::repaint);
        term.getTerminalTextBuffer().addModelListener(() -> bufferChanged = true);
        term.setTtyConnector(started);
        term.start();
        gate.started(System.nanoTime());
        exitedBar.setVisible(false);
        root.remove(empty);
        root.add(term, BorderLayout.CENTER);
        root.revalidate();
        root.repaint();
        if (!gate.isOpen()) {
            gatePoll.start();
        }
        UiErrands.start("terminal-exit", () -> {
            try {
                final int code = started.process().waitFor();
                Edt.later(() -> exited(started, code));
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** Ends the shell and starts a new one in the current directory, the source's when there is one. */
    public void restart() {
        close();
        followSource();
        start();
    }

    /**
     * Where the exit bar and its Restart read the directory, at the moment the bar shows and the moment Restart is
     * clicked: the directory of the panel's session then, not when the shell started.
     */
    public void setDirectorySource(final Supplier<Path> source) {
        this.directorySource = source;
    }

    /** Where the next start opens the shell. */
    public void setDirectory(final Path directory) {
        if (!directory.equals(this.directory)) {
            this.directory = directory;
            showDirectory();
        }
    }

    public Path directory() {
        return directory;
    }

    /**
     * Types {@code text} into the shell, as if pasted. A shell that is not running is started; text sent
     * before it is ready (its first output followed by a short quiet, at most a few seconds) waits and is
     * written in order once it is. Never blocks the EDT.
     */
    public void send(final String text) {
        if (!isRunning()) {
            start();
        }
        final Pty p = pty;
        if (p != null) {
            enqueue(p, text);
        }
    }

    /**
     * Types {@code text} into the shell as {@link #send} does, but never starts one: false, and nothing written, when
     * the shell is not running (record 148).
     */
    public boolean type(final String text) {
        final Pty p = pty;
        if (p == null || !p.process().isAlive()) {
            return false;
        }
        enqueue(p, text);
        return true;
    }

    /**
     * The shell's text from logical line {@code since}, or its last {@code lines} lines when {@code since} is negative,
     * at most {@code maxChars} characters; empty before the first start. Safe off the EDT. See {@link TerminalPort}
     * for the numbering.
     */
    public Optional<TerminalPort.Page> page(final long since, final int lines, final int maxChars) {
        // before the buffer's lock: ps takes milliseconds, and the emulator waits for the lock
        final String job = runningJob().orElse("");
        return ledger.page(since, lines, maxChars, job);
    }

    /** The number of the logical line the cursor is on, the {@code next} of a page; 0 before the first start. */
    public long nextLine() {
        return ledger.next();
    }

    /** Whether a full-screen program (vim, less) holds the alternate screen. */
    public boolean alternateScreen() {
        return ledger.alternate();
    }

    /** {@link System#nanoTime()} of the shell's last output; empty when it has written none. */
    public Optional<Long> lastOutputNanos() {
        final Pty p = pty;
        final long atNanos = p == null ? InputGate.NO_OUTPUT : p.lastOutputNanos();
        return atNanos == InputGate.NO_OUTPUT ? Optional.empty() : Optional.of(atNanos);
    }

    /**
     * Whether the shell runs a job in the foreground: a build, a server, an ssh session. Background helpers the
     * shell starts (a prompt's git daemon, direnv) do not count. Runs {@code ps} once, a few milliseconds; call it
     * on a user action, not on every render.
     */
    public boolean hasRunningJob() {
        return runningJob().isPresent();
    }

    /** The foreground job as typed ("man cat") when the shell runs one, else empty; see {@link #hasRunningJob}. */
    public Optional<String> runningJob() {
        final Pty p = pty;
        if (p == null || !p.process().isAlive()) {
            return Optional.empty();
        }
        try {
            // pty4j's process has no handle: the shell's is looked up by its id, which no other process holds while it
            // runs
            return foregroundJob(p.process().pid(), command.getFirst());
        } catch (final UnsupportedOperationException _) {
            return Optional.of(UNCHECKED_JOB);
        }
    }

    /** The shell this terminal runs, while it runs; empty before a start and after the shell ended. */
    public Optional<Shell> shell() {
        final Pty p = pty;
        if (p == null || !p.process().isAlive()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Shell(p.process().pid(), command.getFirst()));
        } catch (final UnsupportedOperationException _) {
            return Optional.of(new Shell(-1, command.getFirst(), null));
        }
    }

    public void focus() {
        if (term != null) {
            term.requestFocusInWindow();
        }
    }

    /** Ends the shell and frees the emulator. */
    public void close() {
        gatePoll.stop();
        gate.clear(); // never typed into the next shell, which may open elsewhere
        final Pty p = pty;
        pty = null;
        // before the emulator closes, which signals the shell from its own thread: once the shell is gone its children
        // are no longer its descendants

        final List<ProcessHandle> tree = p != null && p.process().isAlive() ? p.terminate() : null;
        removeTerm();
        exitedBar.setVisible(false);
        if (tree != null) {
            final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(KILL_GRACE_MILLIS);
            // a job that ignores the hangup (nohup, a trap, a stuck ssh) would outlive the panel: killed after a grace
            UiErrands.start("terminal-kill", () -> {
                try {
                    p.killRemaining(tree, deadlineNanos);
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
        }
    }

    @Override
    public void zoom(final int steps) {
        setFontSize(fontSize + steps);
    }

    @Override
    public void resetZoom() {
        setFontSize(Theme.mono().getSize2D());
    }

    /** Finds {@code text} in the scrollback and the screen, ignoring case; the first find selects the latest match. */
    @Override
    public int find(final String text, final boolean forward) {
        final Term t = term;
        if (t == null || text.isEmpty()) {
            clearFind();
            return 0;
        }
        final TerminalPanel panel = t.getTerminalPanel();
        final TerminalTextBuffer buffer = t.getTerminalTextBuffer();
        SubstringFinder.FindResult result;
        final SubstringFinder.FindResult old = panel.getFindResult();
        // output that changed the buffer moves or replaces lines, so earlier results point at other text
        if (!text.equals(findText) || bufferChanged || old == null) {
            // the same text again after new output: step on from the match the user was on, when it is still there
            final Point at = text.equals(findText) && old != null && !old.getItems().isEmpty()
                    ? old.selectedItem().getStart() : null;
            findText = text;
            bufferChanged = false; // before the search: a change during it searches again next time
            final SubstringFinder.FindResult found = search(buffer, text);
            panel.setFindResult(found);
            if (found.getItems().isEmpty()) {
                return 0;
            }
            if (at != null && selectAt(found, at)) {
                result = forward ? panel.selectNextFindResultItem() : panel.selectPrevFindResultItem();
            } else {
                // from the first item, "previous" is the last: the latest output
                result = panel.selectPrevFindResultItem();
            }
        } else {
            result = forward ? panel.selectNextFindResultItem() : panel.selectPrevFindResultItem();
        }
        return result == null ? 0 : result.getItems().size();
    }

    @Override
    public void clearFind() {
        findText = "";
        if (term != null) {
            term.getTerminalPanel().setFindResult(null);
        }
    }

    void showExited(final int code) {
        followSource();
        exitedLabel.setText("The shell exited with code " + code);
        restartButton.setText(restartText());
        exitedBar.setVisible(true);
        root.revalidate();
    }

    @TestOnly
    String emptyText() {
        return empty.getText();
    }

    @TestOnly
    String restartButtonText() {
        return restartButton.getText();
    }

    /** {@link #foregroundJobs(Map, long)}, {@code ps} as {@link #foregroundJob(long, String, Function)} takes it. */
    static <K> Map<K, String> foregroundJobs(
            final Map<K, Shell> shells,
            final long boundMillis,
            final Function<List<String>, List<String>> ps
    ) {
        final Map<K, Optional<String>> answered = new ConcurrentHashMap<>();
        final Map<K, Thread> forks = new LinkedHashMap<>();
        shells.forEach((key, shell) -> forks.put(key,
                Threads.fork("terminal-job", () -> answered.put(key, job(shell, ps)))));
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(boundMillis);
        final Map<K, String> jobs = new LinkedHashMap<>();
        for (final Map.Entry<K, Thread> f : forks.entrySet()) {
            try {
                f.getValue().join(Duration.ofNanos(Math.max(1, deadlineNanos - System.nanoTime())));
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            answered.getOrDefault(f.getKey(), Optional.of(UNCHECKED_JOB)).ifPresent(job -> jobs.put(f.getKey(), job));
        }
        return jobs;
    }

    /** {@link #foregroundJob(long, String, Function)} with the system's {@code ps}. */
    static Optional<String> foregroundJob(final long shellPid, final String shell) {
        return foregroundJob(shellPid, shell, TerminalWidget::ps);
    }

    /**
     * What the terminal {@code shellPid} leads runs in front, else empty; {@code shell} is the command the pty started,
     * as a path or a name, and {@code ps} runs {@code ps} with its arguments and returns its non-blank lines, or none
     * when it failed. Fails closed: when {@code ps} fails, times out or prints what cannot be read, the answer is
     * {@link #UNCHECKED_JOB}, so closing asks.
     * <ul>
     *   <li>The pty's process no longer carries the name of a shell (the shell ran {@code exec ssh host}): that
     *       program's name.</li>
     *   <li>The terminal's foreground process group differs from the shell's own: the job as typed, read from the
     *       group's leader ({@link #jobName}); another process of the group when the leader is gone.</li>
     *   <li>Otherwise the shell is in front: empty.</li>
     * </ul>
     * With job control off ({@code set +m}, or a shell started without it) a job runs in the shell's own process
     * group, so the two groups match and this check cannot see the job: it reports none.
     */
    static Optional<String> foregroundJob(
            final long shellPid,
            final String shell,
            final Function<List<String>, List<String>> ps
    ) {
        return foregroundJob(shellPid, ProcessHandle.of(shellPid).orElse(null), shell, ps);
    }

    /**
     * {@link #foregroundJob(long, String, Function)} for the shell whose process is {@code handle}, taken while it ran:
     * its descendants are read only while that process lives, never those of a process given its id since; null reads
     * none.
     */
    static Optional<String> foregroundJob(final long shellPid, final ProcessHandle handle, final String shell,
                                          final Function<List<String>, List<String>> ps) {
        final List<String> self = ps.apply(List.of("-o", "tpgid=,pgid=,comm=", "-p", Long.toString(shellPid)));
        if (self.isEmpty()) {
            return Optional.of(UNCHECKED_JOB);
        }
        final String[] ids = self.getFirst().strip().split("\\s+", 3);
        if (ids.length < 3) {
            return Optional.of(UNCHECKED_JOB);
        }
        final String running = programName(ids[2]);
        if (!running.equals(programName(shell)) && !SHELLS.contains(running)) {
            return Optional.of(running);
        }
        if (ids[0].equals(ids[1]) || ids[0].startsWith("-") || ids[0].equals("0")) {
            return Optional.empty();
        }
        final String foreground = ids[0];
        final String pids = handle == null ? "" : Processes.descendants(handle).stream()
                .map(d -> Long.toString(d.pid())).collect(Collectors.joining(","));
        if (pids.isEmpty()) {
            return Optional.of("a program");
        }
        String member = null;
        for (final String line : ps.apply(List.of("-o", "pid=,pgid=,args=", "-p", pids))) {
            final String[] parts = line.strip().split("\\s+", 3);
            if (parts.length == 3 && parts[1].equals(foreground)) {
                if (parts[0].equals(foreground)) {
                    return Optional.of(jobName(parts[2]));
                }
                member = member == null ? parts[2] : member;
            }
        }
        return Optional.of(member == null ? "a program" : jobName(member));
    }

    /**
     * A job as the user typed it, from its process's arguments: the program's name and what follows. A script run by
     * its interpreter is named by the script, as typed: {@code /bin/sh /usr/bin/man cat} gives {@code man cat}.
     */
    static String jobName(final String args) {
        final String[] words = args.strip().split("\\s+");
        final int from = words.length > 1 && INTERPRETERS.contains(programName(words[0])) && !words[1].startsWith("-")
                ? 1 : 0;
        final StringBuilder sb = new StringBuilder(programName(words[from]));
        for (int i = from + 1; i < words.length; i++) {
            sb.append(' ').append(words[i]);
        }
        return Clip.keepStart(sb.toString(), JOB_CHARS);
    }

    /** {@code /bin/zsh}, {@code -zsh} (a login shell) and {@code zsh} all name {@code zsh}. */
    static String programName(final String comm) {
        String c = comm.strip();
        final int slash = c.lastIndexOf('/');
        c = slash < 0 ? c : c.substring(slash + 1);
        return c.startsWith("-") ? c.substring(1) : c;
    }

    List<String> command() {
        return command;
    }

    /** How many texts wait for the shell, for tests. */
    @TestOnly
    int inputWaiting() {
        return gate.waiting();
    }

    /** The screen's text, for tests. */
    @TestOnly
    String screenText() {
        return term == null ? "" : term.getTerminalTextBuffer().getScreenLines();
    }

    /** The emulator's buffer, for tests; null before the shell starts. */
    TerminalTextBuffer buffer() {
        return term == null ? null : term.getTerminalTextBuffer();
    }

    float fontSize() {
        return fontSize;
    }

    /** {@code menu} with an icon on each item, by the name JediTerm gives it; one it adds later gets the terminal's. */
    static JPopupMenu withIcons(final JPopupMenu menu) {
        for (final Component c : menu.getComponents()) {
            if (c instanceof JMenuItem item) {
                item.setIcon(Icons.get(MENU_ICONS.getOrDefault(item.getText(), "terminal")));
            }
        }
        return menu;
    }

    /** The job {@code shell} runs in front, as {@link #foregroundJobs} reads it. */
    private static Optional<String> job(final Shell shell, final Function<List<String>, List<String>> ps) {
        return shell.pid() < 0 ? Optional.of(UNCHECKED_JOB)
                : foregroundJob(shell.pid(), shell.handle(), shell.command(), ps);
    }

    /**
     * The lines {@code ps} prints for {@code args}, or none when it fails or takes over a second. Its output is read
     * while it runs: a long command line (a {@code java -cp …} child) fills the pipe before {@code ps} can exit.
     */
    private static List<String> ps(final List<String> args) {
        final List<String> command = new ArrayList<>();
        command.add("ps");
        command.addAll(args);
        try {
            final Processes.Result r = Processes.run(command, Duration.ofSeconds(1), PS_MAX_OUT);
            if (r.timedOut()) {
                return List.of();
            }
            return (r.out() + r.stderr()).lines().filter(l -> !l.isBlank()).toList();
        } catch (final IOException _) {
            return List.of();
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return List.of();
        }
    }

    /** Selects the item of {@code result} that starts at {@code at}; false, with the first selected, when none does. */
    private static boolean selectAt(final SubstringFinder.FindResult result, final Point at) {
        for (int i = 0; i < result.getItems().size(); i++) {
            if (result.selectedItem().getStart().equals(at)) {
                return true;
            }
            result.nextFindItem();
        }
        return false;
    }

    private static SubstringFinder.FindResult search(final TerminalTextBuffer buffer, final String text) {
        final SubstringFinder finder = new SubstringFinder(text, true);
        buffer.lock();
        try {
            buffer.processHistoryAndScreenLines(-buffer.getHistoryLinesCount(), -1, new StyledTextConsumer() {
                @Override
                public void consume(
                        final int x,
                        final int y,
                        final TextStyle style,
                        final CharBuffer characters,
                        final int startRow
                ) {
                    CharBuffer chars = characters;
                    int offset = 0;
                    final int length = characters.length();
                    if (characters instanceof SubCharBuffer sub) {
                        chars = sub.getParent();
                        offset = sub.getOffset();
                    }
                    for (int i = offset; i < offset + length; i++) {
                        finder.nextChar(x, y - startRow, chars, i);
                    }
                }

                @Override
                public void consumeNul(
                        final int x,
                        final int y,
                        final int nulIndex,
                        final TextStyle style,
                        final CharBuffer characters,
                        final int startRow
                ) {
                    // blank cells match nothing
                }

                @Override
                public void consumeQueue(final int x, final int y, final int nulIndex, final int startRow) {
                    // end of a line
                }
            });
        } finally {
            buffer.unlock();
        }
        return finder.getResult();
    }

    private void exited(final Pty which, final int code) {
        if (which != pty) {
            return;
        }
        showExited(code);
    }

    private void followSource() {
        final Supplier<Path> source = directorySource;
        final Path now = source == null ? null : source.get();
        if (now != null) {
            setDirectory(now);
        }
    }

    private void showDirectory() {
        empty.setText("Shell in " + Labels.shortPath(directory.toString())
                + KeyText.of(" — click or press ⌃3 to start"));
        if (exitedBar.isVisible() && isStarted()) {
            restartButton.setText(restartText());
        }
    }

    private String restartText() {
        return "Restart in " + Labels.shortPath(directory.toString());
    }

    /** Hands {@code text} to the gate, which writes it now or once {@code p}'s shell is ready. */
    private void enqueue(final Pty p, final String text) {
        if (gate.send(text, System.nanoTime(), p.lastOutputNanos())) {
            gatePoll.start();
        }
    }

    private void pollGate() {
        final Pty p = pty;
        if (p == null || !gate.poll(System.nanoTime(), p.lastOutputNanos())) {
            gatePoll.stop();
        }
    }

    private void write(final String text) {
        final Pty p = pty;
        if (p == null) {
            return;
        }
        try {
            p.write(text);
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot write to the shell", e);
        }
    }

    private void removeTerm() {
        if (term != null) {
            ledger.detach();
            root.remove(term);
            term.close();
            term = null;
            findText = "";
            root.add(empty, BorderLayout.CENTER);
            root.revalidate();
            root.repaint();
        }
    }

    private void setFontSize(final float size) {
        final float s = Zoomable.clampSize(size);
        if (s == fontSize) {
            return;
        }
        fontSize = s;
        if (term != null) {
            term.refont();
        }
    }

    /**
     * A running shell as a job check needs it, read on the EDT so the check can run on another thread: its process id
     * (-1 when unknown), the command the pty started and its process handle, which carries the start time, so the check
     * reads the shell's descendants only while that very process lives (own rule 12); null when unknown.
     */
    public record Shell(long pid, String command, ProcessHandle handle) {

        /** A shell known by its process id alone, its handle as the system lists that id now. */
        public Shell(final long pid, final String command) {
            this(pid, command, pid < 0 ? null : ProcessHandle.of(pid).orElse(null));
        }
    }

    /** The emulator, with a panel whose font can be changed after it was built. */
    private static final class Term extends JediTermWidget {

        Term(final SettingsProvider settings) {
            super(120, 30, settings);
        }

        @Override
        protected TerminalPanel createTerminalPanel(
                final SettingsProvider settings,
                final StyleState style,
                final TerminalTextBuffer buffer
        ) {
            return new Panel(settings, buffer, style);
        }

        void refont() {
            ((Panel) getTerminalPanel()).refont();
        }
    }

    private static final class Panel extends TerminalPanel {

        Panel(final SettingsProvider settings, final TerminalTextBuffer buffer, final StyleState style) {
            super(settings, buffer, style);
        }

        /** JediTerm's right-click menu, its items with the icons every comando menu has (record 156). */
        @Override
        protected JPopupMenu createPopupMenu(final TerminalActionProvider provider) {
            return withIcons(super.createPopupMenu(provider));
        }

        /** Reads the font size from the settings again and resizes the grid to the panel. */
        void refont() {
            reinitFontAndResize();
        }
    }

    /** Colours from the theme; the font is the theme's monospaced font at the terminal's own size. */
    static final class Settings extends DefaultSettingsProvider {

        private final DoubleSupplier size;

        Settings(final DoubleSupplier size) {
            this.size = size;
        }

        @Override
        public Font getTerminalFont() {
            return Theme.mono().deriveFont((float) size.getAsDouble());
        }

        @Override
        public float getTerminalFontSize() {
            return (float) size.getAsDouble();
        }

        @Override
        public TerminalColor getDefaultForeground() {
            final Color ink = Theme.content().ink;
            return TerminalColor.rgb(ink.getRed(), ink.getGreen(), ink.getBlue());
        }

        /** The sixteen colours of the content palette chosen now (record 101). */
        @Override
        public ColorPalette getTerminalColorPalette() {
            return PALETTE;
        }

        @Override
        public TerminalColor getDefaultBackground() {
            // the panels' ground, set once in Theme (record 98)
            final Color g = Theme.ground();
            return TerminalColor.rgb(g.getRed(), g.getGreen(), g.getBlue());
        }

        /** Deprecated in JediTerm, yet still read for text written before the first paint. */
        @Override
        @SuppressWarnings("deprecation")
        public TextStyle getDefaultStyle() {
            return new TextStyle(getDefaultForeground(), getDefaultBackground());
        }

        /**
         * JediTerm binds no key to Select All; on macOS ⌘A selects the buffer, as the Edit menu says. Elsewhere Ctrl+A
         * stays the shell's start of line.
         */
        @Override
        public TerminalActionPresentation getSelectAllActionPresentation() {
            return Platform.macKeys() ? new TerminalActionPresentation("Select All",
                    KeyStroke.getKeyStroke(KeyEvent.VK_A, InputEvent.META_DOWN_MASK))
                    : super.getSelectAllActionPresentation();
        }

        @Override
        public boolean audibleBell() {
            return false;
        }

        @Override
        public int getBufferMaxLinesCount() {
            return 20_000;
        }
    }
}
