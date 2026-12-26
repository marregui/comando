package dev.marregui.comando.ui.panels;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.MonthDay;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.PlanUsage;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Attention;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.icon.IconMenus;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.text.MarkdownHtml;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.text.Tooltips;
import dev.marregui.comando.ui.kit.theme.Gauge;
import dev.marregui.comando.ui.kit.theme.SidebarLook;
import dev.marregui.comando.ui.kit.theme.Style;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.panels.sessions.SessionBar;

/**
 * The window's status: the standing notice on the left, which takes the user to what it is about when clicked and opens
 * the recent notices on a right click (or a click, when it is about nothing to go to); Claude's and Codex's plan usage
 * and the work running across every panel and session on the right. The kit is the Kit tab's KIT row (record 119).
 * The focused panel's session is in the {@link SessionBar}, its connection in the panel's header (record 105).
 */
public final class StatusBar {

    /** At or above this much of a window used, the usage shows as a warning. */
    static final int USAGE_WARN = 75;
    /** At or above this much, as a danger. */
    static final int USAGE_DANGER = 90;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter UTC_TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC);
    /** The work list's width: a session's name and what it waits on, as a recent notice's line. */
    private static final int WORK_WIDTH = 640;
    private static final DateTimeFormatter HOUR_MINUTE = DateTimeFormatter.ofPattern("HH:mm")
            .withZone(ZoneId.systemDefault());
    /** The window that resets within hours; a read may not have it. */
    private static final String SESSION_WINDOW = "Session";
    /** The window that resets on a weekday; its reset says the day as well as the time. */
    private static final String WEEK_WINDOW = "Week";
    /** The date in both tools' reset text: "Oct 15" of "Oct 15 at 1:59pm (Europe/Madrid)" and "Oct 15 at 13:00". */
    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH);
    /** The clock in the reset text: Claude Code's "7:19pm" and "1pm", Codex's "13:00". */
    private static final List<DateTimeFormatter> RESET_CLOCKS = List.of(
            new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("h:mma").toFormatter(Locale.ENGLISH),
            new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("ha").toFormatter(Locale.ENGLISH),
            DateTimeFormatter.ofPattern("H:mm", Locale.ENGLISH));
    /** A session window's reset on the bar, in UTC like the bar's clock. */
    private static final DateTimeFormatter RESET_UTC = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);
    /** A week window's reset on the bar: its weekday as well, in UTC. */
    private static final DateTimeFormatter WEEK_RESET_UTC = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.ENGLISH)
            .withZone(ZoneOffset.UTC);
    /** A reset in the tooltip, with its date, in UTC. */
    private static final DateTimeFormatter TIP_RESET_UTC = DateTimeFormatter
            .ofPattern("EEE MMM d HH:mm", Locale.ENGLISH).withZone(ZoneOffset.UTC);

    private final JPanel root = new JPanel(new BorderLayout());
    private final JLabel notice = new JLabel(" ");
    /** The count at the bar's right: what runs and waits, muted, then what waits for approval, in attention colour. */
    private final JPanel count = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
    private final JLabel work = new JLabel();
    private final JLabel approvals = new JLabel();
    /**
     * The time in UTC, the clock every report and ETA is given in, at the bar's right edge at a fixed width: what grows
     * or shrinks beside it never moves it.
     */
    private final JLabel utc = new JLabel("", SwingConstants.RIGHT);
    /** Claude's plan usage, then Codex's, each a label of its own, or under the console style its gauges. */
    private final Usage claudeUsage = new Usage(PlanUsage.CLAUDE, "Claude Code's /usage");
    private final Usage codexUsage = new Usage(PlanUsage.CODEX, "codex app-server");
    private final IntentSink intents;
    private final Targets targets;
    /** What a click on the count does; a test replaces it, the list needing a window to open on. */
    Runnable workOpener = this::showWork;
    /** The time the work is read at; the system's, or a test's. */
    LongSupplier clock = System::currentTimeMillis;
    /** The state last rendered, which the work list reads when it opens. */
    private AppState state;
    /** The state last drawn whole; null before the first draw. */
    private AppState drawn;
    /** Whether the notice shown had somewhere to go when it was drawn. */
    private boolean linked;
    private List<Notice> history = List.of();
    private Notice shown = Notice.NONE;
    /** Told the session a click on a To read line opens, for the window to land on its report. */
    private Consumer<String> onReport = _ -> { };

    public StatusBar(final IntentSink intents) {
        this(intents, _ -> Optional.empty());
    }

    public StatusBar(final IntentSink intents, final Targets targets) {
        this.intents = intents;
        this.targets = targets;
        root.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0,
                Theme.CARD_BORDER),
                BorderFactory.createEmptyBorder(3, Theme.PAD, 3, Theme.PAD)));
        final JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, Theme.PAD * 2, 0));
        right.add(claudeUsage.label);
        right.add(claudeUsage.gauges);
        right.add(codexUsage.label);
        right.add(codexUsage.gauges);
        count.add(work);
        count.add(approvals);
        right.add(count);
        notice.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        notice.getAccessibleContext().setAccessibleName("Status");
        notice.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(final MouseEvent e) {
                if (e.isPopupTrigger()) {
                    showHistory();
                }
            }

            @Override
            public void mouseReleased(final MouseEvent e) {
                if (e.isPopupTrigger()) {
                    showHistory();
                }
            }

            @Override
            public void mouseClicked(final MouseEvent e) {
                // a control-click is the Mac's right click: its press opened the recent notices
                if (SwingUtilities.isLeftMouseButton(e) && !e.isControlDown()) {
                    goTo(shown);
                }
            }
        });
        root.add(notice, BorderLayout.CENTER);
        final JPanel east = new JPanel(new BorderLayout(Theme.PAD * 2, 0));
        east.add(right, BorderLayout.CENTER);
        east.add(utc, BorderLayout.EAST);
        root.add(east, BorderLayout.EAST);
        utc.getAccessibleContext().setAccessibleName("UTC time");
        utc.setText(utcText(clock.getAsLong()));
        sizeClock();
        work.setForeground(Theme.MUTED);
        approvals.setForeground(Theme.ATTENTION);
        approvals.setVisible(false);
        final MouseAdapter opensWork = new MouseAdapter() {
            @Override
            public void mouseClicked(final MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e) && !e.isControlDown()) {
                    workOpener.run();
                }
            }
        };
        for (final JLabel part : List.of(work, approvals)) {
            part.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            part.setToolTipText("Click to see who is working, and on what");
            part.getAccessibleContext().setAccessibleName("Work");
            part.addMouseListener(opensWork);
        }
        // while the bar is in a window: its window's close stops it
        SidebarLook.whileShown(root, this::followStyle);
    }

    public JComponent component() {
        return root;
    }

    /**
     * Shows a plan's usage limits, Claude's or Codex's, each on its own label: each window's share used, and when the
     * session window resets; the tooltip names the plan when its tool does, has every reset time, says so when the plan
     * has no session window, and counts the earned full resets when the tool reports them. Every time it shows is in
     * UTC, the bar's clock; a reset it cannot read keeps the tool's words in the tooltip. A failed read keeps the last
     * good one, muted, with the reason in the tooltip; with none, shows nothing. Under the console style the plan shows
     * a gauge per window instead, each coloured by its own share as the label is by the worst, with the label's tooltip
     * (record 151).
     */
    public void planUsage(final PlanUsage read) {
        final Usage u = read.provider().equals(PlanUsage.CODEX) ? codexUsage : claudeUsage;
        if (!read.windows().isEmpty()) {
            u.last = read;
        }
        u.showStyle(Theme.style());
        if (u.last == null) {
            return;
        }
        final boolean stale = read != u.last;
        u.label.setText(usageText(u.last));
        final int worst = u.last.windows().stream().mapToInt(PlanUsage.Window::percent).max().orElse(0);
        u.label.setForeground(usageColour(worst, stale));
        final StringBuilder tip = new StringBuilder();
        if (!u.last.plan().isEmpty()) {
            tip.append(MarkdownHtml.escape("Plan: " + u.last.plan())).append("<br>");
        }
        for (final PlanUsage.Window w : u.last.windows()) {
            tip.append(MarkdownHtml.escape(w.name() + ": " + w.percent() + "% used" + (w.resets().isEmpty() ? ""
                    : ", resets " + resetAt(w.resets(), u.last.readAtMillis(), ZoneId.systemDefault())
                    .map(at -> TIP_RESET_UTC.format(at) + " UTC").orElse(w.resets())))).append("<br>");
        }
        if (u.last.windows().stream().noneMatch(w -> w.name().equals(SESSION_WINDOW))) {
            tip.append(MarkdownHtml.escape(u.last.plan().isEmpty() ? u.source + " reports no session window"
                    : "The " + u.last.plan() + " plan has no session window")).append("<br>");
        }
        if (u.last.resets() != PlanUsage.UNKNOWN) {
            tip.append(MarkdownHtml.escape("Full resets available: " + u.last.resets())).append("<br>");
        }
        tip.append(MarkdownHtml.escape("Read at " + RESET_UTC.format(Instant.ofEpochMilli(u.last.readAtMillis()))
                + " UTC from " + u.source + ", every 12 minutes"));
        if (stale) {
            tip.append("<br>").append(MarkdownHtml.escape("The read at "
                    + RESET_UTC.format(Instant.ofEpochMilli(read.readAtMillis())) + " UTC failed: " + read.problem()));
        }
        u.label.setToolTipText("<html>" + tip + "</html>");
        showGauges(u, stale);
    }

    /**
     * The recent notices, newest first (all the state keeps), each with the time it arrived, in a scrolling list; a
     * click on one goes where it is about, a right click offers to copy its full text. Dismiss clears the standing
     * notice.
     */
    public void showHistory() {
        final JPopupMenu menu = historyMenu();
        menu.show(notice, 0, -menu.getPreferredSize().height);
    }

    /** Told of each session a click on a To read line opens, before it opens. */
    public void onReport(final Consumer<String> report) {
        onReport = report;
    }

    public void render(final AppState s) {
        final AppState before = drawn;
        state = s;
        final boolean goes = targets.of(s.notice()).isPresent();
        if (before == null || before.notice() != s.notice() || before.notices() != s.notices() || goes != linked) {
            linked = goes;
            showNotice(s);
        }
        if (before == null || before.runs() != s.runs() || before.sessions() != s.sessions()
                || before.approvals() != s.approvals()) {
            showWork(s);
        }
        drawn = s;
    }

    /** Once a second: a session whose reading turn never came counts as to read with no state change to say so. */
    public void tick() {
        final long nowMillis = clock.getAsLong();
        utc.setText(utcText(nowMillis));
        utc.setToolTipText("UTC; local time " + HOUR_MINUTE.format(Instant.ofEpochMilli(nowMillis)) + " ("
                + ZoneId.systemDefault().getId() + ")");
        if (state != null) {
            showWork(state);
        }
    }

    /** "11:24:05 UTC": the clock the status bar shows. */
    static String utcText(final long millis) {
        return UTC_TIME.format(Instant.ofEpochMilli(millis)) + " UTC";
    }

    /** The UTC clock's label; for tests. */
    @TestOnly
    JLabel utcLabel() {
        return utc;
    }

    /** Claude's usage label; for tests. */
    @TestOnly
    JLabel usageLabel() {
        return claudeUsage.label;
    }

    /** Codex's usage label; for tests. */
    @TestOnly
    JLabel codexUsageLabel() {
        return codexUsage.label;
    }

    /** The standing notice's label; for tests. */
    @TestOnly
    JLabel noticeLabel() {
        return notice;
    }

    /**
     * "Claude Session 5% (resets 17:19 UTC) · Week 43% (resets Thu 11:59 UTC) · Fable 17%": the provider, the plan's
     * name when its tool gives one ("Codex Pro · Week 3% (resets Thu 13:00 UTC)"), then each window; the session's
     * reset is the one that comes within hours, the week's comes with its weekday, both in UTC, the bar's clock.
     * Codex's reads the same. A reset without a date and time it can read is left off the bar, so no time on it is in
     * another zone.
     */
    static String usageText(final PlanUsage u) {
        return usageText(u, ZoneId.systemDefault());
    }

    /** {@link #usageText(PlanUsage)}, reading a reset that names no zone in {@code local}. */
    static String usageText(final PlanUsage u, final ZoneId local) {
        final StringBuilder sb = new StringBuilder(u.provider());
        if (!u.plan().isEmpty()) {
            sb.append(' ').append(u.plan()).append(" ·");
        }
        sb.append(' ');
        final int start = sb.length();
        for (final PlanUsage.Window w : u.windows()) {
            if (sb.length() > start) {
                sb.append(" · ");
            }
            sb.append(w.name()).append(' ').append(w.percent()).append('%');
            final DateTimeFormatter shown = w.name().equals(SESSION_WINDOW) ? RESET_UTC
                    : w.name().equals(WEEK_WINDOW) ? WEEK_RESET_UTC : null;
            if (shown != null) {
                resetAt(w.resets(), u.readAtMillis(), local)
                        .ifPresent(at -> sb.append(" (resets ").append(shown.format(at)).append(" UTC)"));
            }
        }
        return sb.toString();
    }

    /**
     * When a reset falls, read from its text: Claude Code's "Oct 14 at 7:19pm (Europe/Madrid)" in the zone it names,
     * Codex's "Oct 14 at 12:06" in {@code local}, the zone comando's reader words it in. The text has no year: the date
     * is taken in the year that puts it nearest {@code readAtMillis}, so a December read of "Jan 2" is next year's. In
     * the hour a clock goes back, the reset is the first of the two that is not before the read. Empty when the text
     * holds no date, time or zone it can read.
     */
    static Optional<Instant> resetAt(final String resets, final long readAtMillis, final ZoneId local) {
        final int at = resets.lastIndexOf(" at ");
        if (at < 0) {
            return Optional.empty();
        }
        String clock = resets.substring(at + 4).strip();
        ZoneId zone = local;
        final int paren = clock.indexOf(" (");
        if (paren >= 0 && clock.endsWith(")")) {
            try {
                zone = ZoneId.of(clock.substring(paren + 2, clock.length() - 1));
            } catch (final DateTimeException _) {
                return Optional.empty();
            }
            clock = clock.substring(0, paren).strip();
        }
        final MonthDay day;
        try {
            day = MonthDay.parse(resets.substring(0, at).strip(), MONTH_DAY);
        } catch (final DateTimeParseException _) {
            return Optional.empty();
        }
        final Optional<LocalTime> time = clockOf(clock);
        if (time.isEmpty()) {
            return Optional.empty();
        }
        final LocalDate read = LocalDate.ofInstant(Instant.ofEpochMilli(readAtMillis), zone);
        LocalDate nearest = day.atYear(read.getYear());
        for (final int year : new int[]{read.getYear() - 1, read.getYear() + 1}) {
            final LocalDate d = day.atYear(year);
            if (Math.abs(ChronoUnit.DAYS.between(read, d)) < Math.abs(ChronoUnit.DAYS.between(read, nearest))) {
                nearest = d;
            }
        }
        final ZonedDateTime earlier = nearest.atTime(time.get()).atZone(zone);
        final Instant first = earlier.toInstant();
        return Optional.of(first.toEpochMilli() < readAtMillis
                ? earlier.withLaterOffsetAtOverlap().toInstant() : first);
    }

    /** Goes where {@code n} is about; a notice about nothing to go to opens the recent notices instead. */
    void goTo(final Notice n) {
        final Optional<Runnable> target = n.isEmpty() ? Optional.empty() : targets.of(n);
        if (target.isPresent()) {
            target.get().run();
        } else {
            showHistory();
        }
    }

    /** The menu {@link #showHistory} shows, built on the notices and the theme of now. */
    JPopupMenu historyMenu() {
        final JPopupMenu menu = new JPopupMenu();
        final List<Notice> recent = history.reversed();
        final DefaultListModel<Notice> model = new DefaultListModel<>();
        model.addAll(recent);
        final JList<Notice> list = new JList<>(model);
        list.getAccessibleContext().setAccessibleName("Recent notices");
        list.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(final JList<?> l, final Object value, final int index,
                    final boolean selected, final boolean focus) {
                final JLabel c = (JLabel) super.getListCellRendererComponent(l, "", index, selected, focus);
                final Notice n = (Notice) value;
                c.setText(Plain.text(historyLine(n)));
                c.setIcon(Icons.get(icon(n.level()), 14));
                if (!selected) {
                    c.setForeground(color(n.level()));
                }
                c.setToolTipText(Tooltips.wrapped(KeyText.of(n.text()) + (targets.of(n).isPresent()
                        ? " · click to go there, right-click to copy" : " · right-click to copy")));
                return c;
            }
        });
        list.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(final MouseEvent e) {
                copyMenu(e);
            }

            @Override
            public void mouseReleased(final MouseEvent e) {
                copyMenu(e);
            }

            @Override
            public void mouseClicked(final MouseEvent e) {
                final int i = list.locationToIndex(e.getPoint());
                if (i >= 0 && SwingUtilities.isLeftMouseButton(e) && !e.isControlDown()) {
                    final Optional<Runnable> target = targets.of(model.get(i));
                    if (target.isPresent()) {
                        menu.setVisible(false);
                        target.get().run();
                    }
                }
            }

            private void copyMenu(final MouseEvent e) {
                final int i = list.locationToIndex(e.getPoint());
                if (e.isPopupTrigger() && i >= 0) {
                    list.setSelectedIndex(i);
                    noticeMenu(model.get(i)).show(list, e.getX(), e.getY());
                }
            }
        });
        final JScrollPane scroll = new JScrollPane(list);
        scroll.setPreferredSize(new Dimension(640, Math.min(360, Math.max(40, recent.size() * 22 + 6))));
        if (recent.isEmpty()) {
            final JMenuItem none = new JMenuItem("No notices yet", Icons.get("info"));
            none.setEnabled(false);
            menu.add(none);
        } else {
            final JLabel hint = new JLabel("Click a notice to go where it is about; right-click to copy it");
            hint.setForeground(Theme.MUTED);
            hint.setBorder(BorderFactory.createEmptyBorder(2, Theme.PAD, 2, Theme.PAD));
            menu.add(hint);
            menu.add(scroll);
        }
        menu.addSeparator();
        final JMenuItem dismiss = IconMenus.item("Dismiss", "close",
                () -> intents.dispatch(new Intent.DismissNotice()));
        dismiss.setEnabled(!notice.getText().isBlank());
        menu.add(dismiss);
        return menu;
    }

    /** A recent notice's own menu: its full text copied. */
    static JPopupMenu noticeMenu(final Notice n) {
        final JPopupMenu m = new JPopupMenu();
        m.add(IconMenus.item("Copy", "copy", () -> Toolkit.getDefaultToolkit().getSystemClipboard()
                .setContents(new StringSelection(KeyText.of(n.text())), null)));
        return m;
    }

    /**
     * What every session and query is doing in {@code s}: who needs you first, then what is there to read, then who
     * works, then who waits.
     */
    static List<WorkRow> workRows(final AppState s, final long nowMillis) {
        final List<WorkRow> rows = new ArrayList<>();
        for (final SessionState x : s.sessions()) {
            if (Attention.of(s, x, nowMillis) == Attention.TO_READ) {
                rows.add(new WorkRow(1, x.name() + " · to read" + since(x.spec().unreadMillis(), nowMillis),
                        s.homePanel(x.name()).map(PanelState::id), x.name()));
            }
            final int asked = s.pendingApprovals(x.name());
            final String doing = SessionBar.doingText(x).strip();
            if (asked > 0 || !doing.isEmpty()) {
                final String what = asked > 0
                        ? "needs you: " + asked + (asked == 1 ? " request" : " requests")
                                + since(oldestAsk(s, x.name()), nowMillis)
                        : doing;
                final int rank = asked > 0 ? 0 : x.isBusy() ? 2 : 3;
                rows.add(new WorkRow(rank, x.name() + " · " + what, s.homePanel(x.name()).map(PanelState::id)));
            }
        }
        for (final PanelState p : s.panels()) {
            s.runOf(p.id()).filter(r -> r.status().isActive()).ifPresent(r -> rows.add(
                    new WorkRow(2, p.title() + " · query running" + since(r.startedMillis(), nowMillis),
                            Optional.of(p.id()))));
        }
        rows.sort(Comparator.comparingInt(WorkRow::rank));
        return rows;
    }

    /** The work list as it stands at the last render; {@code then} runs before a click on a row goes to its panel. */
    JList<WorkRow> workList(final Runnable then) {
        final DefaultListModel<WorkRow> model = new DefaultListModel<>();
        model.addAll(state == null ? List.of() : workRows(state, clock.getAsLong()));
        final JList<WorkRow> list = new JList<>(model);
        list.getAccessibleContext().setAccessibleName("Work");
        list.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(final JList<?> l, final Object value, final int index,
                                                          final boolean selected, final boolean focus) {
                final JLabel c = (JLabel) super.getListCellRendererComponent(l, "", index, selected, focus);
                final WorkRow r = (WorkRow) value;
                c.setText(Plain.text(r.text()));
                if (!selected && r.rank() == 0) {
                    c.setForeground(Theme.ATTENTION);
                }
                c.setToolTipText(Tooltips.wrapped(r.text() + (!r.toRead().isEmpty() ? " · click to read it"
                        : r.panel().isPresent() ? " · click to go there" : "")));
                return c;
            }
        });
        list.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(final MouseEvent e) {
                final int i = list.locationToIndex(e.getPoint());
                if (i >= 0 && SwingUtilities.isLeftMouseButton(e) && !e.isControlDown()) {
                    go(model.get(i), then);
                }
            }
        });
        return list;
    }

    /** The muted part of the count; for tests. */
    @TestOnly
    JLabel workLabel() {
        return work;
    }

    /** The notice with its time and its whole text, for the tooltip. */
    static String fullLine(final Notice n) {
        return (n.atMillis() > 0 ? TIME.format(Instant.ofEpochMilli(n.atMillis())) + "  " : "") + KeyText.of(n.text());
    }

    static String historyLine(final Notice n) {
        return (n.atMillis() > 0 ? TIME.format(Instant.ofEpochMilli(n.atMillis())) + "  " : "")
                + Clip.keepStart(KeyText.of(n.text()), 160);
    }

    /** The colour of a share used: muted, attention from {@link #USAGE_WARN}, danger from {@link #USAGE_DANGER}. */
    private static Color usageColour(final int percent, final boolean stale) {
        return stale ? Theme.MUTED
                : percent >= USAGE_DANGER ? Theme.DANGER : percent >= USAGE_WARN ? Theme.ATTENTION : Theme.MUTED;
    }

    /** {@code u}'s last read on its gauges, one per window, made again only when its windows are others. */
    private static void showGauges(final Usage u, final boolean stale) {
        final List<PlanUsage.Window> windows = u.last.windows();
        final List<String> captions = new ArrayList<>();
        for (final PlanUsage.Window w : windows) {
            captions.add(u.last.provider().substring(0, Math.min(2, u.last.provider().length()))
                    .toUpperCase(Locale.ROOT) + " " + w.name().toUpperCase(Locale.ROOT));
        }
        if (!captions.equals(gauges(u).stream().map(Gauge::caption).toList())) {
            u.gauges.removeAll();
            for (final String caption : captions) {
                u.gauges.add(new Gauge(caption));
            }
            u.gauges.revalidate();
        }
        final List<Gauge> shown = gauges(u);
        for (int i = 0; i < windows.size(); i++) {
            final int percent = windows.get(i).percent();
            shown.get(i).show(percent, usageColour(percent, stale));
            shown.get(i).setToolTipText(u.label.getToolTipText());
        }
    }

    private static List<Gauge> gauges(final Usage u) {
        final List<Gauge> out = new ArrayList<>();
        for (final Component c : u.gauges.getComponents()) {
            out.add((Gauge) c);
        }
        return out;
    }

    /** The time of day in a reset's clock text, in any of {@link #RESET_CLOCKS}' forms. */
    private static Optional<LocalTime> clockOf(final String clock) {
        for (final DateTimeFormatter f : RESET_CLOCKS) {
            try {
                return Optional.of(LocalTime.parse(clock, f));
            } catch (final DateTimeParseException _) {
                // the next form
            }
        }
        return Optional.empty();
    }

    /** When the oldest request of {@code session} arrived. */
    private static long oldestAsk(final AppState s, final String session) {
        return s.approvals().stream().filter(a -> a.session().equals(session)).mapToLong(Approval::createdMillis).min()
                .orElse(0L);
    }

    /** " · 4 min 02 s" from {@code millis} to {@code nowMillis}; empty for 0, which is not yet started. */
    private static String since(final long millis, final long nowMillis) {
        return millis > 0 ? " · " + Labels.elapsed(nowMillis - millis) : "";
    }

    private static Color color(final Notice.Level level) {
        return switch (level) {
            case INFO -> Theme.MUTED;
            case WARN -> Theme.ATTENTION;
            case ERROR -> Theme.DANGER;
        };
    }

    private static String icon(final Notice.Level level) {
        return switch (level) {
            case INFO -> "info";
            case WARN -> "warning";
            case ERROR -> "error";
        };
    }

    /** The clock's width: its widest text in its font, so it holds as the digits change; again on a theme's font. */
    private void sizeClock() {
        utc.setPreferredSize(null);
        final int width = utc.getFontMetrics(utc.getFont()).stringWidth("00:00:00 UTC") + Theme.SPACE_S;
        utc.setPreferredSize(new Dimension(width, utc.getPreferredSize().height));
        utc.setMinimumSize(utc.getPreferredSize());
    }

    /** Each plan's label or gauges, as the style chosen has it; a theme chosen keeps the reads shown. */
    private void followStyle() {
        sizeClock();
        final Style style = Theme.style();
        claudeUsage.showStyle(style);
        codexUsage.showStyle(style);
        root.revalidate();
        root.repaint();
    }

    /** A To read line opens its session, which may have no panel, at its report; any other line goes to its panel. */
    private void go(final WorkRow r, final Runnable then) {
        if (!r.toRead().isEmpty()) {
            then.run();
            onReport.accept(r.toRead());
            intents.dispatch(r.panel().<Intent>map(Intent.FocusPanel::new)
                    .orElseGet(() -> new Intent.OpenSession(r.toRead(), state.focused(), PanelId.random())));
            return;
        }
        r.panel().ifPresent(p -> {
            then.run();
            intents.dispatch(new Intent.FocusPanel(p));
        });
    }

    /** What the status bar's count stands for, one line each; a click on one goes to its panel. */
    private void showWork() {
        final JPopupMenu menu = new JPopupMenu();
        final JList<WorkRow> list = workList(() -> menu.setVisible(false));
        final JScrollPane scroll = new JScrollPane(list);
        final int rows = list.getModel().getSize();
        scroll.setPreferredSize(new Dimension(WORK_WIDTH, Math.min(360, Math.max(40, rows * 22 + 6))));
        menu.add(scroll);
        final int height = menu.getPreferredSize().height;
        menu.show(count, count.getWidth() - WORK_WIDTH, -height);
    }

    private void showNotice(final AppState s) {
        final Notice n = s.notice();
        shown = n;
        history = s.notices();
        notice.setText(n.text().isEmpty() ? " " : Plain.text(KeyText.of(n.text())));
        notice.setToolTipText(n.text().isEmpty() ? (history.isEmpty() ? null : "Recent notices")
                : Tooltips.wrapped(fullLine(n) + (linked
                ? " · click to go there, right-click for recent notices" : " · click for recent notices")));
        notice.setForeground(color(n.level()));
        notice.setIcon(n.text().isEmpty() ? null : Icons.get(icon(n.level()), 14));
    }

    private void showWork(final AppState s) {
        int running = 0;
        for (final SqlRun r : s.runs()) {
            if (r.status().isActive()) {
                running++;
            }
        }
        final long nowMillis = clock.getAsLong();
        int busy = 0;
        int waiting = 0;
        int toRead = 0;
        for (final SessionState x : s.sessions()) {
            if (x.isBusy()) {
                busy++;
            } else if (x.isWaiting()) {
                waiting++;
            } else if (Attention.of(s, x, nowMillis) == Attention.TO_READ) {
                toRead++;
            }
        }
        final StringBuilder w = new StringBuilder();
        if (running > 0) {
            w.append(running).append(running == 1 ? " query" : " queries").append(" running");
        }
        if (busy > 0) {
            w.append(w.isEmpty() ? "" : " · ").append(busy).append(busy == 1 ? " session" : " sessions")
                    .append(" working");
        }
        if (waiting > 0) {
            w.append(w.isEmpty() ? "" : " · ").append(waiting).append(waiting == 1 ? " session" : " sessions")
                    .append(" waiting on background work");
        }
        if (toRead > 0) {
            w.append(w.isEmpty() ? "" : " · ").append(toRead).append(" to read");
        }
        final int asked = s.approvals().size();
        work.setText(w + (asked > 0 && !w.isEmpty() ? " · " : ""));
        approvals.setText(asked + " waiting for approval");
        approvals.setVisible(asked > 0);
    }

    /** Where a click on a notice goes: what it is about, brought into view and flashed; empty when there is nowhere. */
    public interface Targets {
        Optional<Runnable> of(Notice notice);
    }

    /** One plan's usage: its label, and its gauges, one per window of its last read, which the console style shows. */
    private static final class Usage {
        final JLabel label = new JLabel();
        final JPanel gauges = new JPanel(new FlowLayout(FlowLayout.RIGHT, Theme.SPACE_S, 0));
        /** Where the numbers come from, for the tooltip. */
        final String source;
        /** The last read that had windows; a failed read after it keeps showing it, marked as old. */
        PlanUsage last;

        Usage(final String provider, final String source) {
            this.source = source;
            label.setVisible(false);
            label.getAccessibleContext().setAccessibleName(provider + " plan usage");
            gauges.setOpaque(false);
            gauges.setVisible(false);
        }

        /** The label under the plain style, the gauges under the console style; neither before a good read. */
        void showStyle(final Style style) {
            label.setVisible(last != null && style == Style.PLAIN);
            gauges.setVisible(last != null && style == Style.CONSOLE);
        }
    }

    /**
     * A line of the work list: who, what it does now, and the panel a click goes to, empty when it has none.
     *
     * @param rank   needs you, then to read, then working, then waiting
     * @param toRead the session whose finished work this line stands for, which a click opens at its report; empty on
     *               every other line
     */
    record WorkRow(int rank, String text, Optional<PanelId> panel, String toRead) {

        WorkRow(final int rank, final String text, final Optional<PanelId> panel) {
            this(rank, text, panel, "");
        }
    }
}
