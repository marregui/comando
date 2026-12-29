package dev.marregui.comando.ui.panels.editor;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.HierarchyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import javax.swing.border.Border;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.BadLocationException;
import javax.swing.text.Document;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.schema.Schema;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.desktop.Links;
import dev.marregui.comando.ui.kit.overlay.LockVeil;
import dev.marregui.comando.ui.kit.text.Editors;
import dev.marregui.comando.ui.kit.text.HitMarks;
import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.kit.text.LogLines;
import dev.marregui.comando.ui.kit.text.MarkdownHtml;
import dev.marregui.comando.ui.kit.text.MarkdownPage;
import dev.marregui.comando.ui.kit.text.ReadyPage;
import dev.marregui.comando.ui.kit.text.RenderedMarkdown;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.web.PageView;
import dev.marregui.comando.ui.kit.web.PageViews;
import dev.marregui.comando.ui.widgets.editor.CommandEditor;

/**
 * One editor panel: a header with its connection and its controls, and the command editor; its session is shown in the
 * session bar under the lower panel (record 105). A panel's own text is SQL and prompts; a panel opened on a file, such
 * as a document from the folder tabs (Kit, Brain), is coloured as the file's language, and a Markdown one
 * opens rendered, unless it is longer than {@link #MAX_RENDERED_CHARS}. Such a panel switches between the editor and
 * the rendered text with its header button, which names the other view: Preview while editing, Edit while previewing.
 * An HTML file opens rendered as a page, and switches to its text the same way; a button opens it in the browser.
 * Where no page can be rendered (no display, the renderer failed) it shows as its text, with no switch. A link to a
 * file on this machine, of any kind, double-clicked in the rendered text or followed on the page, opens that file in a
 * panel (record 94).
 * Rendered, there is no text to run: the connection, Run and Clear leave the header, and Stop stays while something
 * runs. A production connection frames the panel in red.
 */
public final class EditorPanel extends JPanel {

    /** The tooltip of the sessions sidebar's menu item that has a session rewrite its panel. */
    public static final String POLISH_TIP =
            "Have the session rewrite the panel's text as a professional Markdown document";

    /** What the Outline button says while it is on and the text has no headings for the pane to show. */
    static final String NO_HEADINGS = "No headings yet: the outline shows with the first; click to turn it off";
    /** How long the outline waits for typing to pause; a judgement, not a measurement: a pause, not a gap in it. */
    static final int OUTLINE_WAIT_MILLIS = 250;
    static final int OUTLINE_WIDTH = 220;
    /** How long a log entry asked for waits for the text to hold it and the panel to be laid out. */
    static final long ENTRY_WAIT_MILLIS = 5_000;
    /**
     * A Markdown text longer than this shows as its text until the reader asks for the preview: its page is rendered
     * off the EDT but laid out on it, and a document of a few hundred KB holds the window for longer than a click may
     * take.
     */
    static final int MAX_RENDERED_CHARS = 200_000;
    private static final System.Logger LOG = System.getLogger(EditorPanel.class.getName());
    private static final int FRAME_WIDTH = 2;
    /** As wide as the production frame, so the panel's content does not move when it comes or goes. */
    private static final Border PLAIN =
            BorderFactory.createEmptyBorder(FRAME_WIDTH, FRAME_WIDTH, FRAME_WIDTH, FRAME_WIDTH);

    private static final String EDIT = "edit";
    private static final String PREVIEW = "preview";

    /** The log said once that HTML files show as text for want of a renderer. EDT only. */
    private static boolean noRendererTold;

    private final IntentSink intents;
    private final CommandEditor editor = new CommandEditor();
    /** Binds, connects and disconnects the panel's connection. */
    private final ConnectionMenu connections;
    /** Follows the links of the text, the preview and the page (record 94). */
    private final PanelLinks links;
    /** The rendered Markdown, as the comparison window renders it too. */
    private final RenderedMarkdown preview = new RenderedMarkdown();
    private final HtmlPane rendered = preview.pane();
    private final JPanel center = new JPanel(new CardLayout());
    /** The body, the text or the preview alone or beside the outline, and the header's Outline button. */
    private final OutlineSide outlines = new OutlineSide(center, this::rendersMarkdown, editor::text, this::goTo);
    private final PanelHeader header = new PanelHeader(outlines.button());
    /** Greys the text, the preview and the outline while the panel's session runs its checkpoint (record 130). */
    private final LockVeil veil = new LockVeil(outlines.body());
    private final SchemaRegistry schemas;
    private final JScrollPane renderedScroll = preview.scroll();
    /** A log's view: it follows the log's end, and brings an entry asked for into view. */
    private final LogView log = new LogView(editor, this::isLog);
    /** The search's hits marked in the text (record 141). */
    private final TextHits hits = new TextHits(editor);
    /** The view an HTML file renders in, made the first time the panel shows it rendered. */
    private final HtmlPage pages;

    /** Underlines where a failed run's error points, once per run. */
    private final ErrorMark errors = new ErrorMark(editor);

    private boolean previewing;
    /** Takes the panel to a heading, in the preview or in the text. */
    private final PanelHeadings headings = new PanelHeadings(editor, rendered, renderedScroll, () -> previewing);
    /** Counts the pages the preview asked for; only the newest is shown. */
    private long previewsAsked;
    /** The next page shown starts at its top: a render that asked for it may be passed over by a reload's. */
    private boolean previewFromTop;
    /** The colour of the production frame showing; null while the panel has none. */
    private Color frameColor;
    private BiConsumer<Path, String> locator = (_, _) -> {
    };
    /** The panel's session runs its checkpoint: the text reads only and nothing runs from it; Stop interrupts it. */
    private boolean locked;
    /** Whether the panel has a connection, whose name shows beside the toggle on the text. */
    private boolean connectionNamed;
    /** Whether the panel's query or its session's turn is active: the one thing a rendered page keeps Stop for. */
    private boolean running;
    private Path file;
    private boolean document;
    private PanelState panel;
    private AppState state;
    /** What the header, the frame and the editor's colours were last drawn from; null before the first draw. */
    private Slices drawn;
    /** The text changes because the file changed on disk, not because the user edits it. EDT only. */
    private boolean reloadingText;
    /** The preview tab was asked to stay, for the user's first edit; asked once. EDT only. */
    private boolean pinAsked;

    public EditorPanel(final PanelState panel, final IntentSink intents, final SchemaRegistry schemas) {
        this(panel, intents, schemas, PageViews::create);
    }

    /** As the shell makes it, its HTML pages rendered in the views {@code pageViews} makes. */
    @TestOnly
    public EditorPanel(
            final PanelState panel,
            final IntentSink intents,
            final SchemaRegistry schemas,
            final Supplier<PageView> pageViews
    ) {
        super(new BorderLayout(0, 0));
        this.panel = panel;
        this.intents = intents;
        this.schemas = schemas;
        this.connections = new ConnectionMenu(intents);
        this.links = new PanelLinks(editor, intents);
        this.pages = new HtmlPage(pageViews, center, () -> file, () -> previewing, this::trusted,
                uri -> links.open(uri.toString(), folder()), this::noRenderer);
        header.browser().addActionListener(_ -> {
            if (file != null) {
                Links.browsePage(file);
            }
        });
        showMode();
        header.mode().addActionListener(_ -> showPreview(!previewing));
        add(header.component(), BorderLayout.NORTH);
        rendered.setLinkHandler(href -> links.open(href, linkFolder()));
        // a link in the text itself, double-clicked as in the rendered page (record 94)
        editor.area().addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(final MouseEvent e) {
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    followLinkAt(editor.area().viewToModel2D(e.getPoint()));
                }
            }
        });
        // a panel opened for a link to one of its headings is laid out after it is made
        renderedScroll.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(final ComponentEvent e) {
                headings.laidOut();
            }
        });
        // a log opened for one of its entries is laid out after it is made
        editor.component().addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(final ComponentEvent e) {
                log.showPendingEntry();
                hits.laidOut();
            }
        });
        center.add(editor.component(), EDIT);
        center.add(renderedScroll, PREVIEW);
        add(veil.component(), BorderLayout.CENTER);

        header.run().addActionListener(_ -> runSelection(Target.AUTO));
        // a block's gutter mark runs that block, or the selection inside it, where the mark says it goes
        editor.onMarkClicked(line -> {
            run(editor.runText(line), Target.AUTO);
            editor.requestFocus();
        });
        header.stop().addActionListener(_ -> intents.dispatch(new Intent.CancelRun(this.panel.id())));
        header.locate().addActionListener(_ -> {
            if (document && file != null) {
                locator.accept(file, "");
            } else if (!this.panel.session().isEmpty()) {
                locator.accept(null, this.panel.session());
            }
        });
        header.clear().addActionListener(_ -> {
            editor.clear();
            editor.requestFocus();
        });
        editor.area().getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(final DocumentEvent e) {
                showClear();
                outlines.soon();
                textChanged();
            }

            @Override
            public void removeUpdate(final DocumentEvent e) {
                showClear();
                outlines.soon();
                textChanged();
            }

            @Override
            public void changedUpdate(final DocumentEvent e) {
                // attributes only: the text is the same
            }
        });
        showClear();
        showLocate();
        final JButton connection = header.connection();
        connection.addActionListener(_ -> connectionMenu().show(connection, 0, connection.getHeight()));
        // without a connection, the icon opens the menu that binds one
        final JButton toggle = header.connectionToggle();
        toggle.addActionListener(_ -> connections.toggle(state, this.panel, toggle));
        // a closed panel leaves its strip for good, a moved one is back in it within the same turn: the page's view is
        // released once the panel has been without a parent for a turn
        addHierarchyListener(e -> {
            final boolean parentChanged = (e.getChangeFlags() & HierarchyEvent.PARENT_CHANGED) != 0;
            if (!parentChanged || e.getChanged() != this) {
                return;
            }
            if (getParent() == null) {
                Edt.later(() -> {
                    if (getParent() == null) {
                        pages.close();
                    }
                });
            } else if (previewing && isHtml() && pages.view() == null) {
                // back in a strip after its page was released: the page is made again
                switchView(true);
            }
        });
    }

    /**
     * The prompt that has the panel's session rewrite {@code text}, the whole of the panel titled {@code title}, as a
     * professional Markdown document and put it in place of the panel's text: the author's intent and facts kept, the
     * sentences addressed to Claude dropped, nothing of its own added but the questions the text leaves open; then a
     * few lines on what changed beyond wording.
     */
    public static String polishPrompt(final String title, final String text) {
        return "Rewrite the text below, the whole text of the comando panel \"" + title
                + "\", as a professional Markdown "
                + "document, and replace the panel's text with it (comando's ui_set_editor, panel \"" + title
                + "\"). Keep the "
                + "author's intent and every fact; correct spelling and names, checking them where you can; give it a "
                + "title "
                + "and numbered sections, and tables where they make it denser; drop the sentences addressed to you as "
                + "instructions; add nothing of your own but a short section of the questions the text leaves open. "
                + "Then say in "
                + "a few lines what changed beyond wording.\n\n" + text.strip();
    }

    /** A chip: a name with an icon, a button that opens its menu; the session bar's too. */
    public static JButton chip() {
        final JButton b = new JButton();
        b.putClientProperty("JButton.buttonType", "toolBarButton");
        b.setFocusable(false);
        return b;
    }

    public static JButton iconButton() {
        final JButton b = new JButton();
        b.putClientProperty("JButton.buttonType", "toolBarButton");
        b.setFocusable(false);
        return b;
    }

    public CommandEditor editor() {
        return editor;
    }

    /**
     * The last {@code max} characters of the text, read without copying the rest: where the user writes what a session
     * is asked, the newest at the end.
     */
    public String textEnd(final int max) {
        final Document d = editor.area().getDocument();
        final int from = Math.max(0, d.getLength() - max);
        try {
            return d.getText(from, d.getLength() - from);
        } catch (final BadLocationException _) {
            return "";
        }
    }

    /** The first {@code max} characters of the text, read without copying the rest: a log's text may be large. */
    public String textStart(final int max) {
        final Document d = editor.area().getDocument();
        try {
            return d.getText(0, Math.min(max, d.getLength()));
        } catch (final BadLocationException _) {
            return "";
        }
    }

    /**
     * The panel's file, once it has one, and whether it is a {@code document}: a file opened in the panel rather than
     * the panel's own. A document is coloured as its language and, when Markdown or HTML, shows rendered first; the
     * panel's own text stays SQL and prompts, in the editor. A Markdown or HTML file offers the Edit switch (an HTML
     * one only where a page can be rendered), any other file does not.
     */
    public void file(final Path file, final boolean document) {
        if (Objects.equals(file, this.file) && document == this.document) {
            return;
        }
        final boolean opened = document && !(this.document && Objects.equals(file, this.file));
        final boolean pageShown = previewing && pages.view() != null;
        this.file = file;
        this.document = document;
        if (opened) {
            pages.behind(false);
        }
        if (!isHtml()) {
            pages.close();
        }
        editor.syntax(document && file != null ? Editors.styleFor(file) : CommandEditor.PANEL_STYLE);
        // a log belongs to the program writing it: read here, never written
        editor.area().setEditable(!isLog() && !locked);
        if (opened && isLog()) {
            log.opened();
        }
        showClear();
        showLocate();
        final boolean renders = rendersAsPage();
        header.mode().setVisible(renders);
        outlines.button().setVisible(renders && !isHtml());
        if (opened || renders != outlineShows()) {
            outlines.layOut();
        }
        header.browser().setVisible(document && isHtml());
        if (!renders && previewing()) {
            showPreview(false);
        } else if (renders && opened && !isHtml() && tooLongToRender(textLength())) {
            if (previewing()) {
                switchView(false);
            }
        } else if (renders && opened && !hits.shown()) {
            showPreview(true);
        } else if (pageShown && previewing && pages.view() == null) {
            // the page showing was closed with its file: what the panel holds now shows rendered in its place
            switchView(true);
        }
    }

    /**
     * False for a log: nothing writes into it, neither the user nor a tool. A panel locked by its session's checkpoint
     * is editable still: a prompt another session sends is written into it (record 130); only the user's typing waits.
     */
    public boolean editable() {
        return !isLog();
    }

    /** Whether the panel's session runs its checkpoint: the panel reads only, greyed, until it ends (record 130). */
    public boolean locked() {
        return locked;
    }

    /** A document ending in {@code .log}: read-only, and it follows its end as it grows. */
    public boolean isLog() {
        return document && file != null && PanelTexts.isLog(file);
    }

    /**
     * Marks {@code marks} in the text, the current one brighter with the caret on it and scrolled to the middle; the
     * marks before go (record 141).
     */
    public void showHits(final HitMarks marks) {
        // the hits are marked in the text: a Markdown document shows it, the keyboard left where it is
        hits.show(marks, () -> {
            if (previewing) {
                switchView(false);
            }
        });
    }

    public void clearHits() {
        hits.clear();
    }

    /**
     * The outline as the user wants it in panels opened from now: shown or not, and {@code keep} hears each change of
     * it in this panel (record 113).
     */
    public void outline(final boolean wanted, final Consumer<Boolean> keep) {
        outlines.want(wanted, keep);
    }

    /**
     * What takes the keyboard when the panel gets it back: the rendered page while it shows (an HTML file's page view,
     * else the rendered Markdown), else the text.
     */
    public Component focusTarget() {
        if (!previewing) {
            return editor.area();
        }
        return isHtml() && pages.view() != null ? pages.view().component() : rendered;
    }

    /** Whether the panel's file is an HTML page, which renders in a page view. */
    public boolean isHtml() {
        return file != null && Links.isPage(file);
    }

    /** The panel's file; null before it has one. */
    public Path file() {
        return file;
    }

    /** The page view while it shows the panel's HTML file rendered; empty while the text shows, or for other files. */
    public Optional<PageView> shownPage() {
        return previewing && isHtml() ? Optional.ofNullable(pages.view()) : Optional.empty();
    }

    /**
     * How the panel's text is written to its file now, before a page that was edited renders again: completes once
     * written. The shell's, once.
     */
    public void onSaveNow(final Supplier<CompletableFuture<String>> save) {
        pages.onSaveNow(save);
    }

    /**
     * How a followed link opens its file: the shell opens it in a panel, or brings forward the panel that has it; with
     * the heading the link names after {@code #}, or null.
     */
    public void onOpenFile(final BiConsumer<Path, String> open) {
        links.onOpenFile(open);
    }

    /**
     * Scrolls the preview to the heading whose id is {@code fragment}: now when it is laid out, else once it is. A
     * panel showing its text, not the preview, stays as it is.
     */
    public void showHeading(final String fragment) {
        headings.show(fragment);
    }

    /** The rendered view; for tests. */
    @TestOnly
    public HtmlPane rendered() {
        return rendered;
    }

    public boolean previewing() {
        return previewing;
    }

    /** Shows the text to edit, when it shows rendered and may be edited. */
    public void edit() {
        if (header.mode().isVisible() && previewing) {
            showPreview(false);
        }
    }

    /** Switches between the text to edit and the rendered page; a file that renders as no page stays as text. */
    public void togglePreview() {
        if (header.mode().isVisible()) {
            showPreview(!previewing());
        }
    }

    /** Where the Locate button shows a document's file, or the panel's session, in the sidebar. */
    public void onLocate(final BiConsumer<Path, String> locate) {
        locator = locate;
    }

    /** For tests. */
    @TestOnly
    public boolean clearOffered() {
        return header.clear().isVisible() && header.clear().isEnabled();
    }

    /**
     * The file changed outside comando: the editor takes the text, and the preview shows it when it is on; an HTML
     * file's page reads the file again. A log whose caret was at its end stays at the end.
     */
    public void reload(final String text) {
        // a preview of a text already too long was asked for, so it stays
        final boolean outgrown = tooLongToRender(text.length()) && !tooLongToRender(textLength());
        reloadingText = true;
        try {
            if (isLog()) {
                log.reload(text);
            } else {
                editor.reload(text);
            }
        } finally {
            reloadingText = false;
        }
        log.showPendingEntry();
        if (isHtml() && previewing() && pages.view() != null) {
            pages.load();
        } else if (!isLog() && !isHtml() && previewing() && outgrown) {
            switchView(false);
        } else if (!isLog() && previewing()) {
            renderPreview(false);
        }
    }

    /**
     * Shows the entry of the log written at {@code atMillis} or within {@link LogLines#SLACK_MILLIS} after it: the
     * caret goes to its line, which scrolls to the upper third of the view and flashes. While the text does not hold it
     * (the file is read again after the entry is written) or the panel is not laid out, it waits, for
     * {@link #ENTRY_WAIT_MILLIS}.
     */
    public void showLogEntry(final long atMillis) {
        log.showEntry(atMillis, ENTRY_WAIT_MILLIS);
    }

    public PanelState panel() {
        return panel;
    }

    /** Empties the editor, as the panel's Clear does; the session bar's Wrap up uses it. */
    public void clearText() {
        editor.clear();
    }

    /** Runs the selection or the block under the caret; a rendered page has neither. */
    public void runSelection(final Target target) {
        if (!previewing) {
            run(editor.runText(), target);
        }
    }

    /**
     * Takes the state without drawing it, for a panel behind another tab; {@link #render} draws it once shown. The lock
     * of a checkpoint and the mark of a failed run are set all the same: they change the text, not only its looks.
     */
    public void hold(final PanelState p, final AppState s) {
        panel = p;
        state = s;
        lock(session(p, s).map(SessionState::isCheckpointing).orElse(false));
        errors.mark(s.runOf(p.id()));
    }

    /** Draws the panel, unless it was last drawn from the same panel, connection, session, query and schema. */
    public void render(final PanelState p, final AppState s) {
        final Optional<ConnectionState> c = p.connection().isEmpty() ? Optional.empty() : s.connection(p.connection());
        final Optional<SessionState> x = session(p, s);
        final Slices now = new Slices(p, c.orElse(null), x.orElse(null), s.runOf(p.id()).orElse(null),
                p.connection().isEmpty() ? Schema.EMPTY : schemas.of(p.connection()));
        hold(p, s);
        if (!now.same(drawn)) {
            draw(now, c, x);
            drawn = now;
        }
        pages.reloadWhenTrustChanged();
    }

    /** Whether the veil greys the panel; for tests. */
    @TestOnly
    public boolean veiled() {
        return veil.shown();
    }

    public JPopupMenu connectionMenu() {
        return connections.menu(state, panel);
    }

    /** Whether new lines keep the log's view at its end; for tests. */
    boolean followsEnd() {
        return log.followsEnd();
    }

    /** The marks of the hits shown, start and end each, in the text's order; for tests. */
    List<int[]> hitMarks() {
        return hits.marks();
    }

    /** Where the current hit's mark starts, -1 for none; for tests. */
    int currentHit() {
        return hits.current();
    }

    /** Whether the outline shows: wanted, the text renders as a page, and it has headings. */
    boolean outlineShows() {
        return outlines.shows();
    }

    /** The outline; for tests. */
    @TestOnly
    OutlinePane outlinePane() {
        return outlines.pane();
    }

    /**
     * Goes to {@code section}: the preview scrolls its heading to the top, the text puts its line at the top with the
     * caret at its start; the keyboard goes there.
     */
    void goTo(final MarkdownHtml.Section section) {
        headings.goTo(section);
    }

    /**
     * Where the panel's links are read from: its file's folder; for the panel's own text, its session's working
     * directory; else none.
     */
    Path linkFolder() {
        final Path folder = folder();
        if (folder != null || state == null) {
            return folder;
        }
        return state.session(panel.session()).map(x -> Path.of(x.spec().workDir())).orElse(null);
    }

    /**
     * Follows the link in the text at {@code offset}, if there is one there: a web address, a {@code [[name]]} note, a
     * Markdown link or a {@code path:line} reference, as the transcript finds them. Reads only the line it is on.
     */
    boolean followLinkAt(final int offset) {
        return links.followAt(offset, linkFolder(), panel.session());
    }

    @TestOnly
    boolean previewOffered() {
        return header.mode().isVisible();
    }

    /** The mode button's name: the view a click switches to; for tests. */
    @TestOnly
    String modeLabel() {
        return header.mode().getAccessibleContext().getAccessibleName();
    }

    /** For tests. */
    @TestOnly
    boolean browserOffered() {
        return header.browser().isVisible();
    }

    /** For tests: the Locate button. */
    @TestOnly
    JButton locateButton() {
        return header.locate();
    }

    /** For tests: the Clear button's click. */
    @TestOnly
    void clickClear() {
        header.clear().doClick();
    }

    /** The 1-based position a database error names ("Position: 38"), or 0. */
    @TestOnly
    static int errorPosition(final String error) {
        return ErrorMark.position(error);
    }

    private static Optional<SessionState> session(final PanelState p, final AppState s) {
        return p.session().isEmpty() ? Optional.empty() : s.session(p.session());
    }

    private static boolean markdownName(final Path file) {
        final String n = lowerName(file);
        return n.endsWith(".md") || n.endsWith(".markdown");
    }

    private static String lowerName(final Path file) {
        final Path name = file.getFileName();
        return name == null ? "" : name.toString().toLowerCase(Locale.ROOT);
    }

    private static boolean tooLongToRender(final int chars) {
        return chars > MAX_RENDERED_CHARS;
    }

    /**
     * Renders the text off the EDT and shows its page, from the top when {@code top}, else with the caret kept. Only
     * the newest page is shown, and none once the preview is off; a text that cannot be rendered is said in a notice.
     */
    private void renderPreview(final boolean top) {
        previewFromTop |= top;
        final String text = editor.text();
        final Path folder = folder();
        final long mine = ++previewsAsked;
        headings.awaitPage();
        UiErrands.start("preview-render", () -> {
            final MarkdownPage page;
            try {
                page = MarkdownPage.render(text, folder, MarkdownHtml.Marks.NONE, MarkdownHtml.Anchors.NONE);
            } catch (final RuntimeException e) {
                Edt.later(() -> {
                    if (mine == previewsAsked) {
                        headings.pageShown(); // no page comes: a heading asked for waits no longer
                        intents.dispatch(Intent.Notify.logged(LOG, Notice.Level.ERROR,
                                "Cannot render the preview of " + panel.title() + ": " + e, e));
                    }
                });
                return;
            }
            Edt.later(() -> {
                if (mine == previewsAsked) {
                    rendered.prepare(page, ready -> {
                        if (mine == previewsAsked) {
                            showPage(ready);
                        }
                    });
                }
            });
        });
    }

    private void showPage(final ReadyPage page) {
        final int at = previewFromTop ? 0 : rendered.getCaretPosition();
        previewFromTop = false;
        rendered.show(page);
        rendered.setCaretPosition(Math.min(at, rendered.getDocument().getLength()));
        headings.pageShown();
    }

    private void draw(final Slices now, final Optional<ConnectionState> c, final Optional<SessionState> x) {
        showLocate();
        header.showConnection(c);
        frame(c.isPresent() && c.get().spec().prod() ? Theme.DANGER : null);
        editor.setSchema(now.schema());
        // with no open database, the text is prompts and notes: nothing is coloured as SQL
        editor.sqlLive(c.map(cs -> cs.status().isUsable()).orElse(false));
        running = now.run() != null && now.run().status().isActive() || x.map(SessionState::isBusy).orElse(false);
        header.stop().setEnabled(running);
        connectionNamed = c.isPresent();
        showTextTools();
    }

    /**
     * The text changed: the hits' marks no longer sit on them, and a preview tab the user edits stays (record 141); a
     * reload of the file from disk is not the user's edit.
     */
    private void textChanged() {
        clearHits();
        if (!reloadingText && isHtml()) {
            pages.behind(true);
        }
        if (panel.preview() && !pinAsked && !reloadingText) {
            Edt.later(this::pinIfEdited);
        }
    }

    private void pinIfEdited() {
        // a file loaded into the panel leaves nothing to undo; the user's edit does
        if (!pinAsked && panel.preview() && editor.area().canUndo()) {
            pinAsked = true;
            intents.dispatch(new Intent.PinPanel(panel.id()));
        }
    }

    /**
     * A panel's own text, a Markdown file and an HTML file show rendered, and switch to the text to edit; an HTML file
     * shows as its text when no page can be rendered here.
     */
    private boolean rendersAsPage() {
        return rendersMarkdown() || isHtml() && !pages.noRenderer();
    }

    /** A panel's own text and a Markdown file render as Markdown, with an outline of their headings. */
    private boolean rendersMarkdown() {
        return file == null || markdownName(file);
    }

    private int textLength() {
        return editor.area().getDocument().getLength();
    }

    /** No page view can be made here: HTML files show as their text, the switch hidden, and the log says so once. */
    private void noRenderer(final UnsupportedOperationException e) {
        header.mode().setVisible(false);
        if (!noRendererTold) {
            noRendererTold = true;
            LOG.log(System.Logger.Level.WARNING, "cannot render HTML pages, they show as their text [file="
                    + file + ", reason=" + e.getMessage() + ']');
        }
    }

    /**
     * Whether {@code file} is a page comando's own work made or keeps: in a folder the Files tab lists (the kit's,
     * the brain's, the user's own), in a session's working directory, or in Claude Code's temporary folder of this
     * user. Only such pages run their scripts, since a script on a {@code file:} page can read any file on this
     * machine (record 190).
     */
    private boolean trusted(final Path file) {
        return state != null && PageTrust.trusted(file, state);
    }

    /**
     * Frames the panel in {@code color}, or in nothing visible when null. The border is set only when it changes, which
     * a theme's other red does too: setting one lays the panel out and paints it again.
     */
    private void frame(final Color color) {
        if (color == null ? getBorder() != PLAIN : !color.equals(frameColor)) {
            frameColor = color;
            setBorder(color == null ? PLAIN : BorderFactory.createLineBorder(color, FRAME_WIDTH));
        }
    }

    private void showPreview(final boolean on) {
        switchView(on);
        if (!on) {
            editor.requestFocus();
        }
    }

    /**
     * Shows the rendered page when {@code wanted}, else the text, the keyboard left where it is. An HTML file stays as
     * its text when no page view can be made.
     */
    private void switchView(final boolean wanted) {
        final boolean html = isHtml();
        final boolean on = wanted && (!html || pages.ready());
        previewing = on;
        // a page still being rendered for the view left is not shown
        previewsAsked++;
        showMode();
        if (on && html) {
            pages.show();
        } else if (on) {
            renderPreview(true);
        } else {
            headings.forget();
        }
        ((CardLayout) center.getLayout()).show(center, !on ? EDIT : html ? HtmlPage.CARD : PREVIEW);
        showClear();
        showTextTools();
    }

    /** The folder of the panel's file, which its Markdown's relative image links resolve against; null before one. */
    private Path folder() {
        return file == null ? null : file.toAbsolutePath().getParent();
    }

    private void showClear() {
        header.showClear(document, previewing, locked, textLength() > 0);
    }

    private void showTextTools() {
        header.showTextTools(previewing, connectionNamed, running);
    }

    private void showLocate() {
        header.showLocate(document && file != null, panel != null && !panel.session().isEmpty());
    }

    private void showMode() {
        header.showMode(previewing, isHtml());
    }

    private void run(final String text, final Target target) {
        if (!text.isBlank() && !locked) {
            intents.dispatch(new Intent.RunText(panel.id(), text, target));
        }
    }

    /**
     * Locks the panel while its session runs its checkpoint, or unlocks it (record 130): the text reads only and the
     * view greys with the session's other views; Run and Clear are off, Stop stays on and interrupts the checkpoint.
     */
    private void lock(final boolean on) {
        if (on == locked) {
            return;
        }
        locked = on;
        editor.area().setEditable(!isLog() && !on);
        header.run().setEnabled(!on);
        veil.show(on);
        showClear();
    }

    /** The parts of the state the panel draws; each is null where the panel has none, but its own and the schema. */
    private record Slices(
            PanelState panel,
            ConnectionState connection,
            SessionState session,
            SqlRun run,
            Schema schema
    ) {
        /** Whether each part is the same instance in {@code o}: the state keeps the instance of a part left alone. */
        boolean same(final Slices o) {
            return o != null && panel == o.panel && connection == o.connection && session == o.session && run == o.run
                    && schema == o.schema;
        }
    }
}
