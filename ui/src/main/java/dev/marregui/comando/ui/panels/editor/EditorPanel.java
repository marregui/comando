package dev.marregui.comando.ui.panels.editor;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.HierarchyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Rectangle2D;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JViewport;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.BadLocationException;
import javax.swing.text.DefaultHighlighter;
import javax.swing.text.Document;
import javax.swing.text.Element;
import javax.swing.text.Highlighter;

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;
import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.schema.Schema;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.RunStatus;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.async.Debouncer;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.desktop.Links;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.icon.IconMenus;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.overlay.Flash;
import dev.marregui.comando.ui.kit.overlay.LockVeil;
import dev.marregui.comando.ui.kit.text.Editors;
import dev.marregui.comando.ui.kit.text.HitMarks;
import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.kit.text.LogLines;
import dev.marregui.comando.ui.kit.text.MarkdownHtml;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.text.RenderedMarkdown;
import dev.marregui.comando.ui.kit.text.SourceLinks;
import dev.marregui.comando.ui.kit.text.TextLinks;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.web.PageView;
import dev.marregui.comando.ui.kit.web.PageViews;
import dev.marregui.comando.ui.widgets.editor.CommandEditor;



/**
 * One editor panel: a header with its connection and its controls, and the command editor; its session is shown in the
 * session bar under the lower panel (record 105). A panel's own text is SQL and prompts; a panel opened on a file, such
 * as a document from the folder tabs (Kit, Brain), is coloured as the file's language, and a Markdown one
 * opens rendered. Such a panel switches between the editor and the rendered text with its header button, which names
 * the other view: Preview while editing, Edit while previewing. An HTML file opens rendered as a page, and switches to
 * its text the same way; a button opens it in the browser. Where no page can be rendered (no display, the renderer
 * failed) it shows as its text, with no switch. A link to a file on this machine, of any kind, double-clicked in the
 * rendered text or followed on the page, opens that file in a panel (record 94).
 * Rendered, there is no text to run: the connection, Run and Clear leave the header, and Stop stays while something
 * runs. A production connection frames the panel in red.
 */
public final class EditorPanel extends JPanel {

    private final IntentSink intents;
    private final CommandEditor editor = new CommandEditor();
    private final JButton connection = chip();
    private final JButton connectionToggle = iconButton();
    /** The most characters of a connection's name shown beside its icon; the tooltip has it whole. */
    static final int NAME_CHARS = 24;
    /** A tooltip is one short line (`UiKeysTest`). */
    static final int TIP_CHARS = 80;
    private final JButton run = iconButton();
    private final JButton stop = iconButton();
    /** Empties the panel's own text in one step ⌘Z takes back; a document, a file of its own, is never emptied here. */
    private final JButton clear = iconButton();
    /**
     * Shows where the panel comes from in the sidebar (record 119): a document's file in the folder tab that holds
     * it, else the panel's session in the Sessions tab; not there for a panel with neither.
     */
    private final JButton locate = iconButton();
    private BiConsumer<Path, String> locator = (file, session) -> {
    };
    /** Shows the other view: the rendered Markdown while the text is edited, the text while it shows rendered. */
    private final JButton mode = iconButton();
    /** Opens an HTML document in the browser, which renders it; shown for HTML only. */
    private final JButton browser = iconButton();
    /** What the Outline button says while it is on and the text has no headings for the pane to show. */
    static final String NO_HEADINGS = "No headings yet: the outline shows with the first; click to turn it off";
    /** Shows or hides the document's outline at the right (record 113); shown where the text renders as a page. */
    private final JButton outlineButton = iconButton();
    private final OutlinePane outline = new OutlinePane();
    /** The text or the preview at the left, the outline at the right, while the outline shows. */
    private final JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT);
    /** What the panel's body holds: the text or the preview, alone or beside the outline. */
    private final JPanel body = new JPanel(new BorderLayout());
    /** Greys the text, the preview and the outline while the panel's session runs its checkpoint (record 130). */
    private final LockVeil veil = new LockVeil(body);
    /** The panel's session runs its checkpoint: the text reads only and nothing runs from it; Stop interrupts it. */
    private boolean locked;
    /** Whether the user wants the outline in this panel; it shows only where the text renders as a page. */
    private boolean outlineWanted;
    /** Hears the user show or hide the outline, so the next panel opens the same way. */
    private Consumer<Boolean> outlineKept = on -> { };
    /** Reads the headings again once typing pauses. */
    private final Debouncer outlineWait = new Debouncer(OUTLINE_WAIT_MILLIS, this::readOutline);
    /** The text read for the outline last, so a read already under way for older text is not shown. */
    private String outlineText;
    static final int OUTLINE_WAIT_MILLIS = 250;
    static final int OUTLINE_WIDTH = 220;
    private boolean previewing;
    /** Whether the panel has a connection, whose name shows beside the toggle on the text. */
    private boolean connectionNamed;
    /** Whether the panel's query or its session's turn is active: the one thing a rendered page keeps Stop for. */
    private boolean running;
    /** The rendered Markdown, as the comparison window renders it too. */
    private final RenderedMarkdown preview = new RenderedMarkdown();
    private final HtmlPane rendered = preview.pane();
    private final JPanel center = new JPanel(new CardLayout());
    private Path file;
    private boolean document;
    private final SchemaRegistry schemas;
    private PanelState panel;
    private AppState state;
    private BiConsumer<Path, String> opener = (f, heading) -> {
    };
    private final JScrollPane renderedScroll = preview.scroll();
    /** A heading the preview scrolls to once it is laid out; null when none waits. EDT only. */
    private String pendingHeading;
    /** How long a log entry asked for waits for the text to hold it and the panel to be laid out. */
    static final long ENTRY_WAIT_MILLIS = 5_000;
    /** The log entry's time to scroll to once the text holds it, {@link Long#MIN_VALUE} when none waits. EDT only. */
    private long pendingEntry = Long.MIN_VALUE;
    /**
     * A log's view shows its end, so what is appended keeps it there: true when it opens, then as the reader leaves it,
     * scrolled up to read, or brings it back to the end. Read and written on the EDT.
     */
    private boolean followsEnd = true;
    /** The view moves because a reload moves it, not the reader: {@link #followsEnd} stays as it was. */
    private boolean reloading;
    /** The log's viewport, watched once the panel holds a log. */
    private JViewport watched;
    private long pendingEntryUntil;
    private final Highlighter.HighlightPainter hitPainter =
            new DefaultHighlighter.DefaultHighlightPainter(Theme.FIND_MATCH);
    private final Highlighter.HighlightPainter currentHitPainter =
            new DefaultHighlighter.DefaultHighlightPainter(Theme.FIND_CURRENT);
    /** The highlights of the hits marked (record 141), taken off as the text changes. EDT only. */
    private final List<Object> hitTags = new ArrayList<>();
    /** The marks shown, start and end each, in the text's order. EDT only. */
    private List<int[]> hitMarks = List.of();
    /** Where the current hit's mark starts; -1 for none. EDT only. */
    private int currentHit = -1;
    /** Where the caret was put for the current hit, scrolled to the middle once laid out; -1 for none. EDT only. */
    private int hitCaret = -1;
    /** The current hit waits for the text to be laid out to come to the middle of the view. EDT only. */
    private boolean hitWaits;
    /** The text shows a search's hits: a Markdown document shows its text, where they are marked. EDT only. */
    private boolean showsHits;
    /** The text changes because the file changed on disk, not because the user edits it. EDT only. */
    private boolean reloadingText;
    /** The preview tab was asked to stay, for the user's first edit; asked once. EDT only. */
    private boolean pinAsked;
    private static final System.Logger LOG = System.getLogger(EditorPanel.class.getName());
    private static final String PAGE = "page";
    /** Makes the view an HTML file renders in, the first time the panel shows it rendered. EDT only. */
    private final Supplier<PageView> pageViews;
    /**
     * The view the HTML file renders in; null before it first shows rendered, once the file is no longer HTML, and
     * once the panel is closed. EDT only.
     */
    private PageView page;
    /** The file {@link #page} loaded last; null before it loads one. EDT only. */
    private Path pageFile;
    /** Whether {@link #pageFile} was loaded with its scripts on. EDT only. */
    private boolean pageScripts;
    /** No view could be made for this panel: its HTML file shows as text, with no switch. EDT only. */
    private boolean noRenderer;
    /** The log said once that HTML files show as text for want of a renderer. EDT only. */
    private static boolean noRendererTold;
    /** The text was edited since the page loaded the file: the page loads it once the edit is saved. EDT only. */
    private boolean pageBehind;
    /** Writes the panels' text to their files now; completes with null, or with the reason it was not written. */
    private Supplier<CompletableFuture<String>> saveNow = () -> CompletableFuture.completedFuture(null);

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
        this.pageViews = pageViews;
        run.setIcon(Icons.get("play"));
        run.getAccessibleContext().setAccessibleName("Run");
        stop.setIcon(Icons.get("stop"));
        stop.getAccessibleContext().setAccessibleName("Stop");
        clear.setIcon(Icons.get("clear"));
        clear.getAccessibleContext().setAccessibleName("Clear");
        browser.setIcon(Icons.get("browser"));
        connectionToggle.getAccessibleContext().setAccessibleName("Connect or disconnect");
        final JPanel header = new JPanel(new BorderLayout());
        header.setBorder(BorderFactory.createEmptyBorder(4, Theme.GAP, 4, Theme.GAP));
        // the tools at the right, the connection first: its icon connects or disconnects and shows the state, its name
        // binds another; icons close together
        final JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 2, 0));
        right.add(connectionToggle);
        right.add(connection);
        run.setToolTipText(KeyText.of("Run the selection or block (⌘⏎); to Claude ⌘⇧⏎, as SQL ⌥⏎"));
        stop.setToolTipText(KeyText.of("Stop the running SQL or interrupt the session (⌘.)"));
        clear.setToolTipText(KeyText.of("Clear the text (⌘Z brings it back)"));
        // a click leaves the keyboard in the editor, ready for the next edit or run: every icon button is unfocusable
        browser.setToolTipText("Open the page in the browser");
        browser.getAccessibleContext().setAccessibleName("Open in the browser");
        browser.setVisible(false);
        browser.addActionListener(e -> {
            if (file != null) {
                Links.browsePage(file);
            }
        });
        showMode();
        mode.addActionListener(e -> showPreview(!previewing));
        outlineButton.setIcon(Icons.get("outline"));
        outlineButton.getAccessibleContext().setAccessibleName("Outline");
        showOutlineButton();
        outlineButton.addActionListener(e -> {
            outlineWanted = !outlineWanted;
            outlineKept.accept(outlineWanted);
            layOutBody();
        });
        outline.onOpen(this::goTo);
        split.setBorder(BorderFactory.createEmptyBorder());
        split.setContinuousLayout(true);
        // the outline at the right, beside the tools' button that shows it; a wider panel widens the text
        split.setResizeWeight(1);
        right.add(browser);
        right.add(outlineButton);
        right.add(mode);
        right.add(run);
        right.add(stop);
        right.add(locate);
        right.add(clear);
        header.add(right, BorderLayout.EAST);
        add(header, BorderLayout.NORTH);
        rendered.setLinkHandler(href -> Links.open(href, linkFolder(), (f, heading) -> opener.accept(f, heading)));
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
                scrollToPendingHeading();
            }
        });
        // a log opened for one of its entries is laid out after it is made
        editor.component().addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(final ComponentEvent e) {
                showPendingEntry();
                if (hitWaits) {
                    centreHit();
                }
            }
        });
        center.add(editor.component(), EDIT);
        center.add(renderedScroll, PREVIEW);
        body.add(center, BorderLayout.CENTER);
        add(veil.component(), BorderLayout.CENTER);

        run.addActionListener(e -> runSelection(Target.AUTO));
        // a block's gutter mark runs that block, or the selection inside it, where the mark says it goes
        editor.onMarkClicked(line -> {
            run(editor.runText(line), Target.AUTO);
            editor.requestFocus();
        });
        stop.addActionListener(e -> intents.dispatch(new Intent.CancelRun(this.panel.id())));
        locate.addActionListener(e -> {
            if (document && file != null) {
                locator.accept(file, "");
            } else if (!this.panel.session().isEmpty()) {
                locator.accept(null, this.panel.session());
            }
        });
        clear.addActionListener(e -> {
            editor.clear();
            editor.requestFocus();
        });
        editor.area().getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(final DocumentEvent e) {
                showClear();
                outlineSoon();
                textChanged();
            }

            @Override
            public void removeUpdate(final DocumentEvent e) {
                showClear();
                outlineSoon();
                textChanged();
            }

            @Override
            public void changedUpdate(final DocumentEvent e) {
                // attributes only: the text is the same
            }
        });
        showClear();
        showLocate();
        connection.addActionListener(e -> connectionMenu().show(connection, 0, connection.getHeight()));
        connectionToggle.addActionListener(e -> toggleConnection());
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
                        closePage();
                    }
                });
            } else if (previewing && isHtml() && page == null) {
                // back in a strip after its page was released: the page is made again
                switchView(true);
            }
        });
    }

    /** The tooltip of the sessions sidebar's menu item that has a session rewrite its panel. */
    public static final String POLISH_TIP = "Have the session rewrite the panel's text as a professional Markdown document";

    /**
     * The prompt that has the panel's session rewrite {@code text}, the whole of the panel titled {@code title}, as a
     * professional Markdown document and put it in place of the panel's text: the author's intent and facts kept, the
     * sentences addressed to Claude dropped, nothing of its own added but the questions the text leaves open; then a
     * few lines on what changed beyond wording.
     */
    public static String polishPrompt(final String title, final String text) {
        return "Rewrite the text below, the whole text of the comando panel \"" + title + "\", as a professional Markdown "
                + "document, and replace the panel's text with it (comando's ui_set_editor, panel \"" + title + "\"). Keep the "
                + "author's intent and every fact; correct spelling and names, checking them where you can; give it a title "
                + "and numbered sections, and tables where they make it denser; drop the sentences addressed to you as "
                + "instructions; add nothing of your own but a short section of the questions the text leaves open. Then say in "
                + "a few lines what changed beyond wording.\n\n" + text.strip();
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
        } catch (final BadLocationException e) {
            return "";
        }
    }

    /** The first {@code max} characters of the text, read without copying the rest: a log's text may be large. */
    public String textStart(final int max) {
        final Document d = editor.area().getDocument();
        try {
            return d.getText(0, Math.min(max, d.getLength()));
        } catch (final BadLocationException e) {
            return "";
        }
    }

    private static final String EDIT = "edit";
    private static final String PREVIEW = "preview";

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
        final boolean pageShown = previewing && page != null;
        this.file = file;
        this.document = document;
        if (opened) {
            pageBehind = false;
        }
        if (!isHtml()) {
            closePage();
        }
        editor.syntax(document && file != null ? Editors.styleFor(file) : CommandEditor.PANEL_STYLE);
        // a log belongs to the program writing it: read here, never written
        editor.area().setEditable(!isLog() && !locked);
        if (opened && isLog()) {
            followEnd();
            followsEnd = true;
            watchView();
        }
        showClear();
        showLocate();
        final boolean renders = rendersAsPage();
        mode.setVisible(renders);
        outlineButton.setVisible(renders && !isHtml());
        if (opened || renders != outlineShows()) {
            layOutBody();
        }
        browser.setVisible(document && isHtml());
        if (!renders && previewing()) {
            showPreview(false);
        } else if (renders && opened && !showsHits) {
            showPreview(true);
        } else if (pageShown && previewing && page == null) {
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

    private void followEnd() {
        editor.area().setCaretPosition(editor.area().getDocument().getLength());
    }

    /**
     * A log is a live view of its file: what was appended is added at the end, and the reader's caret, selection and
     * scroll stay as they were; while the view shows the end it stays at the end. A file that did not grow from the
     * text shown (rolled over, truncated) replaces it.
     */
    private void reloadLog(final String text) {
        final RSyntaxTextArea area = editor.area();
        final boolean follow = followsEnd;
        final boolean selecting = area.getSelectionStart() != area.getSelectionEnd();
        reloading = true;
        try {
            final String shown = editor.text();
            if (text.length() >= shown.length() && text.startsWith(shown)) {
                if (text.length() > shown.length()) {
                    editor.grow(text.substring(shown.length()));
                }
            } else {
                editor.reload(text);
            }
            if (follow) {
                if (!selecting) {
                    followEnd();
                }
                showEnd();
            }
        } finally {
            reloading = false;
        }
    }

    /** Scrolls the log's view to its last line, the caret and the selection left where they are. */
    private void showEnd() {
        final JViewport v = viewport();
        if (v == null || v.getView() == null) {
            return;
        }
        // the text grew: the view takes its new height now, laid out directly (validate waits for a window on screen)
        v.doLayout();
        final int bottom = Math.max(0, v.getView().getHeight() - v.getExtentSize().height);
        if (v.getViewPosition().y != bottom) {
            v.setViewPosition(new Point(v.getViewPosition().x, bottom));
        }
    }

    /** Whether the view shows the text's last line. */
    private boolean viewAtEnd(final JViewport v) {
        final Rectangle seen = v.getViewRect();
        return seen.y + seen.height >= v.getView().getHeight() - editor.area().getLineHeight();
    }

    private JViewport viewport() {
        return (JViewport) SwingUtilities.getAncestorOfClass(JViewport.class, editor.area());
    }

    /**
     * Watches the log's view: the reader scrolling up stops the following, back to the end resumes it; a log that
     * comes back to the front while following shows its end, as it grew while hidden.
     */
    private void watchView() {
        final JViewport v = viewport();
        if (v == null || v == watched) {
            return;
        }
        watched = v;
        final Dimension[] extent = {v.getExtentSize()};
        v.addChangeListener(e -> {
            final Dimension now = v.getExtentSize();
            // laid out with a size: a tab never shown has none, and nothing scrolls it
            if (reloading || !isLog() || now.height <= 0) {
                return;
            }
            if (!now.equals(extent[0])) {
                // the view was resized or laid out, not scrolled: a log that follows its end shows it again
                extent[0] = now;
                if (followsEnd) {
                    Edt.later(this::showEndFollowing);
                }
                return;
            }
            followsEnd = viewAtEnd(v);
        });
        editor.area().addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0 && editor.area().isShowing()
                    && isLog() && followsEnd) {
                Edt.later(this::showEndFollowing);
            }
        });
    }

    /** Shows the end of a log that still follows it, without the move counting as the reader's. */
    private void showEndFollowing() {
        if (!followsEnd || !isLog()) {
            return;
        }
        reloading = true;
        try {
            showEnd();
        } finally {
            reloading = false;
        }
    }

    /** Whether new lines keep the log's view at its end; for tests. */
    boolean followsEnd() {
        return followsEnd;
    }

    /**
     * Marks {@code marks} in the text, the current one brighter with the caret on it and scrolled to the middle; the
     * marks before go (record 141).
     */
    public void showHits(final HitMarks marks) {
        clearHits();
        final Map<Integer, Integer> ends = new TreeMap<>();
        int caret = -1;
        for (int i = 0; i < marks.hits().size(); i++) {
            final HitMarks.Hit hit = marks.hits().get(i);
            final String line = lineText(hit.line());
            if (line == null) {
                // a hit on the file's name, or on a line the text no longer has: the file's top
                if (i == marks.current()) {
                    caret = 0;
                }
                continue;
            }
            final int lineStart = lineStart(hit.line());
            final List<Integer> starts = hit.startsIn(line);
            for (final int start : starts) {
                ends.put(lineStart + start, lineStart + start + hit.match().length());
            }
            if (i == marks.current()) {
                currentHit = starts.isEmpty() ? -1 : lineStart + hit.nearestIn(line, starts);
                caret = starts.isEmpty() ? lineStart : currentHit;
                showsHits = true;
            }
        }
        final Highlighter highlighter = editor.area().getHighlighter();
        final List<int[]> made = new ArrayList<>();
        try {
            for (final Map.Entry<Integer, Integer> e : ends.entrySet()) {
                final Highlighter.HighlightPainter painter = e.getKey() == currentHit ? currentHitPainter : hitPainter;
                hitTags.add(highlighter.addHighlight(e.getKey(), e.getValue(), painter));
                made.add(new int[]{e.getKey(), e.getValue()});
            }
        } catch (final BadLocationException e) {
            throw new IllegalStateException("a mark lies on a line of the text", e);
        }
        hitMarks = List.copyOf(made);
        showsHits |= !made.isEmpty();
        // the hits are marked in the text: a Markdown document shows it, the keyboard left where it is
        if (showsHits && previewing) {
            switchView(false);
        }
        if (caret >= 0) {
            editor.area().setCaretPosition(caret);
            hitCaret = caret;
            // once the caret has scrolled itself into view and the text card is laid out
            Edt.later(this::centreHit);
        }
    }

    public void clearHits() {
        if (hitTags.isEmpty() && hitCaret < 0) {
            return;
        }
        final Highlighter highlighter = editor.area().getHighlighter();
        for (final Object tag : hitTags) {
            highlighter.removeHighlight(tag);
        }
        hitTags.clear();
        hitMarks = List.of();
        currentHit = -1;
        hitCaret = -1;
        hitWaits = false;
    }

    /** The marks of the hits shown, start and end each, in the text's order; for tests. */
    List<int[]> hitMarks() {
        return hitMarks;
    }

    /** Where the current hit's mark starts, -1 for none; for tests. */
    int currentHit() {
        return currentHit;
    }

    /**
     * Scrolls the current hit to the middle of the view; a text not laid out yet does it once it is. A hit on the
     * file's name shows its top.
     */
    private void centreHit() {
        hitWaits = false;
        if (hitCaret < 0) {
            return;
        }
        final RSyntaxTextArea area = editor.area();
        final JViewport port = viewport();
        if (port == null || port.getExtentSize().height <= 0) {
            hitWaits = true;
            return;
        }
        try {
            final Rectangle2D at = area.modelToView2D(Math.min(hitCaret, area.getDocument().getLength()));
            if (at == null) {
                hitWaits = true;
                return;
            }
            final int height = port.getExtentSize().height;
            area.scrollRectToVisible(new Rectangle(0, Math.max(0, (int) at.getY() - height / 2), 1, height));
        } catch (final BadLocationException _) {
            // the offset is clamped to the text
        }
    }

    /** The text of line {@code number}, from 1, without its line end; null for a line the text does not have. */
    private String lineText(final int number) {
        final RSyntaxTextArea area = editor.area();
        if (number <= 0 || number > area.getLineCount()) {
            return null;
        }
        try {
            final int start = area.getLineStartOffset(number - 1);
            final String text = area.getText(start, area.getLineEndOffset(number - 1) - start);
            return text.endsWith("\n") ? text.substring(0, text.length() - 1) : text;
        } catch (final BadLocationException e) {
            throw new IllegalStateException("the line is in the text", e);
        }
    }

    private int lineStart(final int number) {
        try {
            return editor.area().getLineStartOffset(number - 1);
        } catch (final BadLocationException e) {
            throw new IllegalStateException("the line is in the text", e);
        }
    }

    /**
     * The text changed: the hits' marks no longer sit on them, and a preview tab the user edits stays (record 141); a
     * reload of the file from disk is not the user's edit.
     */
    private void textChanged() {
        clearHits();
        if (!reloadingText && isHtml()) {
            pageBehind = true;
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
     * The outline as the user wants it in panels opened from now: shown or not, and {@code keep} hears each change of
     * it in this panel (record 113).
     */
    public void outline(final boolean wanted, final Consumer<Boolean> keep) {
        outlineWanted = wanted;
        outlineKept = keep;
        layOutBody();
    }

    /**
     * What takes the keyboard when the panel gets it back: the rendered page while it shows (an HTML file's page view,
     * else the rendered Markdown), else the text.
     */
    public Component focusTarget() {
        if (!previewing) {
            return editor.area();
        }
        return isHtml() && page != null ? page.component() : rendered;
    }

    /** Whether the outline shows: wanted, the text renders as a page, and it has headings. */
    boolean outlineShows() {
        return body.getComponentCount() > 0 && body.getComponent(0) == split;
    }

    /** The outline; for tests. */
    OutlinePane outlinePane() {
        return outline;
    }

    /** Whether the outline follows the text: wanted, and the text renders as a page. */
    private boolean outlineReads() {
        return outlineWanted && rendersMarkdown();
    }

    /** Lays the body out as the outline stands, and reads the headings when it follows the text. */
    private void layOutBody() {
        placeOutline();
        if (outlineReads()) {
            readOutline();
        }
    }

    /** Puts the outline beside the text or the preview while it follows a text that has headings, else removes it. */
    private void placeOutline() {
        final boolean on = outlineReads() && !outline.sections().isEmpty();
        showOutlineButton();
        if (on == outlineShows()) {
            return;
        }
        final Component typing = keyboardInCenter();
        body.removeAll();
        if (on) {
            split.setLeftComponent(center);
            split.setRightComponent(outline.component());
            body.add(split, BorderLayout.CENTER);
            placeDivider();
        } else {
            body.add(center, BorderLayout.CENTER);
        }
        body.revalidate();
        body.repaint();
        if (typing != null) {
            typing.requestFocusInWindow();
        }
    }

    /** What has the window's keyboard in the text or the preview, which a move loses; null when it is elsewhere. */
    private Component keyboardInCenter() {
        final Window window = SwingUtilities.getWindowAncestor(body);
        final Component owner = window == null ? null : window.getMostRecentFocusOwner();
        return owner != null && SwingUtilities.isDescendingFrom(owner, center) ? owner : null;
    }

    /** The outline {@link #OUTLINE_WIDTH} wide at the split's right, once the split has a width. */
    private void placeDivider() {
        if (split.getWidth() > 0) {
            split.setDividerLocation(Math.max(0, split.getWidth() - OUTLINE_WIDTH - split.getDividerSize()));
            return;
        }
        split.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(final ComponentEvent e) {
                if (split.getWidth() > 0) {
                    split.removeComponentListener(this);
                    placeDivider();
                }
            }
        });
    }

    private void showOutlineButton() {
        outlineButton.setToolTipText(outlineReads() && outline.sections().isEmpty() ? NO_HEADINGS
                : outlineWanted ? "Hide the outline"
                : "Show the document's outline: a double click on a heading goes to it");
    }

    /** The text changed: the outline reads its headings again once typing pauses, while it follows the text. */
    private void outlineSoon() {
        if (outlineReads()) {
            outlineWait.request();
        }
    }

    /** Reads the headings off the EDT and lists them, unless the text changed again meanwhile. */
    private void readOutline() {
        final String text = editor.text();
        outlineText = text;
        UiErrands.start("outline", () -> {
            final List<MarkdownHtml.Section> sections = MarkdownHtml.sections(text);
            Edt.later(() -> {
                if (text.equals(outlineText)) {
                    outline.show(sections);
                    placeOutline();
                }
            });
        });
    }

    /**
     * Goes to {@code section}: the preview scrolls its heading to the top, the text puts its line at the top with the
     * caret at its start; the keyboard goes there.
     */
    void goTo(final MarkdownHtml.Section section) {
        if (previewing) {
            showHeading(section.id());
            rendered.requestFocusInWindow();
            return;
        }
        final RSyntaxTextArea area = editor.area();
        try {
            final int at = area.getLineStartOffset(Math.min(section.line(), Math.max(0, area.getLineCount() - 1)));
            area.setCaretPosition(at);
            final Rectangle2D r = area.modelToView2D(at);
            if (r != null && SwingUtilities.getAncestorOfClass(JViewport.class, area) instanceof JViewport port) {
                final int max = Math.max(0, area.getHeight() - port.getExtentSize().height);
                port.setViewPosition(new Point(port.getViewPosition().x, Math.min(max, (int) r.getY())));
            }
        } catch (final BadLocationException e) {
            return;
        }
        area.requestFocusInWindow();
    }

    /**
     * A panel's own text, a Markdown file and an HTML file show rendered, and switch to the text to edit; an HTML file
     * shows as its text when no page can be rendered here.
     */
    private boolean rendersAsPage() {
        return rendersMarkdown() || isHtml() && !noRenderer;
    }

    /** A panel's own text and a Markdown file render as Markdown, with an outline of their headings. */
    private boolean rendersMarkdown() {
        return file == null || markdownName(file);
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
        return previewing && isHtml() ? Optional.ofNullable(page) : Optional.empty();
    }

    /**
     * How the panel's text is written to its file now, before a page that was edited renders again: completes once
     * written. The shell's, once.
     */
    public void onSaveNow(final Supplier<CompletableFuture<String>> save) {
        saveNow = save;
    }

    /**
     * The page view, made the first time an HTML file renders; false when none can be made here, which leaves HTML
     * files as their text, the switch hidden.
     */
    private boolean pageReady() {
        if (page != null) {
            return true;
        }
        if (noRenderer) {
            return false;
        }
        final PageView made;
        try {
            made = pageViews.get();
        } catch (final UnsupportedOperationException e) {
            noRenderer = true;
            mode.setVisible(false);
            if (!noRendererTold) {
                noRendererTold = true;
                LOG.log(System.Logger.Level.WARNING, "cannot render HTML pages, they show as their text [file="
                        + file + ", reason=" + e.getMessage() + ']');
            }
            return false;
        }
        page = made;
        made.onLink(uri -> Links.open(uri.toString(), folder(), (f, heading) -> opener.accept(f, heading)));
        center.add(made.component(), PAGE);
        return true;
    }

    /**
     * Shows the panel's HTML file in the page view. Text edited since the page loaded is written to the file first;
     * the page loads it once written, unless the panel moved on meanwhile.
     */
    private void showPage() {
        if (!pageBehind) {
            loadPage();
            return;
        }
        pageBehind = false;
        final PageView shown = page;
        final Path at = file;
        saveNow.get().whenComplete((_, _) -> Edt.later(() -> {
            if (page == shown && previewing && at.equals(file)) {
                loadPage();
            }
        }));
    }

    /** The page loads the panel's file, or reads it again when it has it already. */
    private void loadPage() {
        final boolean scripts = trusted(file);
        if (file.equals(pageFile) && scripts == pageScripts) {
            page.reload();
        } else {
            pageFile = file;
            pageScripts = scripts;
            page.load(file, scripts);
        }
    }

    /**
     * Loads the page again when whether it may run its scripts changed since it loaded: a panel opened on a page is
     * given its file before its first state, which has no folders yet, so the page first loads with its scripts off.
     */
    private void reloadWhenTrustChanged() {
        if (page != null && pageFile != null && trusted(pageFile) != pageScripts) {
            pageScripts = !pageScripts;
            page.load(pageFile, pageScripts);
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

    /** Takes the page view out of the panel, then closes it; nothing when there is none. */
    private void closePage() {
        final PageView v = page;
        if (v == null) {
            return;
        }
        page = null;
        pageFile = null;
        pageScripts = false;
        center.remove(v.component());
        v.close();
    }

    private static boolean markdownName(final Path file) {
        final String n = lowerName(file);
        return n.endsWith(".md") || n.endsWith(".markdown");
    }

    private static String lowerName(final Path file) {
        final Path name = file.getFileName();
        return name == null ? "" : name.toString().toLowerCase(Locale.ROOT);
    }

    /**
     * How a followed link opens its file: the shell opens it in a panel, or brings forward the panel that has it; with
     * the heading the link names after {@code #}, or null.
     */
    public void onOpenFile(final BiConsumer<Path, String> open) {
        opener = open;
    }

    /**
     * Scrolls the preview to the heading whose id is {@code fragment}: now when it is laid out, else once it is. A
     * panel showing its text, not the preview, stays as it is.
     */
    public void showHeading(final String fragment) {
        if (!previewing) {
            return;
        }
        pendingHeading = fragment;
        scrollToPendingHeading();
    }

    private void scrollToPendingHeading() {
        if (pendingHeading == null || !previewing || renderedScroll.getHeight() <= 0) {
            return;
        }
        final String heading = pendingHeading;
        pendingHeading = null;
        rendered.scrollToHeading(heading);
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
        final Element root = editor.area().getDocument().getDefaultRootElement();
        if (offset < 0) {
            return false;
        }
        final Element line = root.getElement(root.getElementIndex(offset));
        String text;
        try {
            text = editor.area().getText(line.getStartOffset(), line.getEndOffset() - line.getStartOffset());
        } catch (final BadLocationException e) {
            return false;
        }
        final TextLinks.Ref ref = TextLinks.at(text, offset - line.getStartOffset(), true);
        if (ref == null) {
            return false;
        }
        if (ref.href().startsWith(SourceLinks.SCHEME)) {
            intents.dispatch(new Intent.OpenFile(panel.session(), SourceLinks.path(ref.href()), SourceLinks.line(ref.href())));
            return true;
        }
        return Links.open(ref.href(), linkFolder(), (f, heading) -> opener.accept(f, heading));
    }

    /** The rendered view; for tests. */
    @TestOnly
    public HtmlPane rendered() {
        return rendered;
    }

    boolean previewOffered() {
        return mode.isVisible();
    }

    /** The mode button's name: the view a click switches to; for tests. */
    String modeLabel() {
        return mode.getAccessibleContext().getAccessibleName();
    }

    public boolean previewing() {
        return previewing;
    }

    /** Shows the text to edit, when it shows rendered and may be edited. */
    public void edit() {
        if (mode.isVisible() && previewing) {
            showPreview(false);
        }
    }

    /** Switches between the text to edit and the rendered page; a file that renders as no page stays as text. */
    public void togglePreview() {
        if (mode.isVisible()) {
            showPreview(!previewing());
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
        final boolean on = wanted && (!html || pageReady());
        previewing = on;
        showMode();
        if (on && html) {
            showPage();
        } else if (on) {
            preview.show(editor.text(), folder());
        } else {
            pendingHeading = null;
        }
        ((CardLayout) center.getLayout()).show(center, !on ? EDIT : html ? PAGE : PREVIEW);
        showClear();
        showTextTools();
    }

    /** The folder of the panel's file, which its Markdown's relative image links resolve against; null before one. */
    private Path folder() {
        return file == null ? null : file.toAbsolutePath().getParent();
    }

    /** For tests. */
    boolean browserOffered() {
        return browser.isVisible();
    }

    /** Clear is offered for the panel's own text while it is edited, and does something only when there is text. */
    private void showClear() {
        clear.setVisible(!document && !previewing);
        clear.setEnabled(!locked && !previewing && editor.area().getDocument().getLength() > 0);
    }

    /** The connection and Run work on the text, which a rendered page lacks; Stop stays while something runs. */
    private void showTextTools() {
        connectionToggle.setVisible(!previewing);
        connection.setVisible(!previewing && connectionNamed);
        run.setVisible(!previewing);
        stop.setVisible(!previewing || running);
    }

    /** The Locate button: the files icon for a document, the Sessions tab's for a session's panel, else none. */
    private void showLocate() {
        final boolean isFile = document && file != null;
        final boolean isSession = panel != null && !panel.session().isEmpty();
        locate.setVisible(isFile || isSession);
        locate.setIcon(Icons.locate(isFile ? "files" : "session"));
        locate.setToolTipText(isFile ? "Show the file in the sidebar" : "Show the session in the Sessions tab");
        locate.getAccessibleContext().setAccessibleName(isFile ? "Show in Files" : "Show in Sessions");
    }

    /** Where the Locate button shows a document's file, or the panel's session, in the sidebar. */
    public void onLocate(final BiConsumer<Path, String> locate) {
        locator = locate;
    }

    /** For tests: the Locate button. */
    JButton locateButton() {
        return locate;
    }

    /** For tests. */
    @TestOnly
    public boolean clearOffered() {
        return clear.isVisible() && clear.isEnabled();
    }

    /** For tests: the Clear button's click. */
    void clickClear() {
        clear.doClick();
    }

    private void showMode() {
        final String label = previewing ? "Edit" : "Preview";
        mode.setIcon(Icons.get(previewing ? "edit" : "preview"));
        final String language = isHtml() ? "HTML" : "Markdown";
        mode.setToolTipText(KeyText.of(previewing ? "Edit the " + language + " (⌘⇧M)"
                : "Show the " + (isHtml() ? "page" : "Markdown") + " rendered (⌘⇧M)"));
        mode.getAccessibleContext().setAccessibleName(label);
    }

    /**
     * The file changed outside comando: the editor takes the text, and the preview shows it when it is on; an HTML
     * file's page reads the file again. A log whose caret was at its end stays at the end.
     */
    public void reload(final String text) {
        reloadingText = true;
        try {
            if (isLog()) {
                reloadLog(text);
            } else {
                editor.reload(text);
            }
        } finally {
            reloadingText = false;
        }
        showPendingEntry();
        if (isHtml() && previewing() && page != null) {
            loadPage();
        } else if (!isLog() && previewing()) {
            final int at = rendered.getCaretPosition();
            rendered.setMarkdown(text, folder());
            rendered.setCaretPosition(Math.min(at, rendered.getDocument().getLength()));
        }
    }

    /**
     * Shows the entry of the log written at {@code atMillis} or within {@link LogLines#SLACK_MILLIS} after it: the
     * caret goes to its line, which scrolls to the upper third of the view and flashes. While the text does not hold it
     * (the file is read again after the entry is written) or the panel is not laid out, it waits, for
     * {@link #ENTRY_WAIT_MILLIS}.
     */
    public void showLogEntry(final long atMillis) {
        pendingEntry = atMillis;
        pendingEntryUntil = System.currentTimeMillis() + ENTRY_WAIT_MILLIS;
        showPendingEntry();
    }

    private void showPendingEntry() {
        if (pendingEntry == Long.MIN_VALUE) {
            return;
        }
        if (System.currentTimeMillis() > pendingEntryUntil) {
            pendingEntry = Long.MIN_VALUE;
            return;
        }
        final RSyntaxTextArea area = editor.area();
        final JViewport port = (JViewport) SwingUtilities.getAncestorOfClass(JViewport.class, area);
        if (port == null || port.getHeight() <= 0) {
            return;
        }
        final int at = LogLines.offsetOf(editor.text(), pendingEntry);
        if (at < 0) {
            return;
        }
        pendingEntry = Long.MIN_VALUE;
        area.setCaretPosition(at);
        try {
            final Rectangle2D line = area.modelToView2D(at);
            final int height = port.getExtentSize().height;
            area.scrollRectToVisible(new Rectangle(0, Math.max(0, (int) line.getY() - height / 3), 1, height));
        } catch (final BadLocationException e) {
            return; // the offset was just found in this text
        }
        Flash.line(area, at);
    }

    /** The failed run whose error position is underlined, so a re-render does not mark it again. */
    private long errorMarked = -1;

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

    private void run(final String text, final Target target) {
        if (!text.isBlank() && !locked) {
            intents.dispatch(new Intent.RunText(panel.id(), text, target));
        }
    }

    public void render(final PanelState p, final AppState s) {
        panel = p;
        state = s;
        showLocate();
        final Optional<ConnectionState> c = p.connection().isEmpty() ? Optional.empty() : s.connection(p.connection());
        final Optional<SessionState> x = p.session().isEmpty() ? Optional.empty() : s.session(p.session());
        // the connection: one icon in the state's colour, a click connects or disconnects; the name beside it binds
        // another
        if (c.isPresent()) {
            final ConnectionState cs = c.get();
            connectionToggle.setIcon(Icons.get(connectionIcon(cs.status())));
            final String name = cut(cs.name(), NAME_CHARS);
            connectionToggle.setToolTipText(cut(name + " " + statusWord(cs.status()) + "; click to " + (cs.status().isUsable() ? "disconnect" : "connect")
                    + "; its name binds another" + (cs.error().isEmpty() ? "" : " · " + cs.error()), TIP_CHARS));
            connection.setText(name + " ▾");
            connection.setToolTipText(cut(cs.spec().label() + "; click to bind another connection or unbind", TIP_CHARS));
            setBorder(cs.spec().prod() ? BorderFactory.createLineBorder(Theme.DANGER, 2) : BorderFactory.createEmptyBorder(2, 2, 2, 2));
        } else {
            connectionToggle.setIcon(Icons.get("database-off"));
            connectionToggle.setToolTipText("No connection; click to bind one");
            setBorder(BorderFactory.createEmptyBorder(2, 2, 2, 2));
        }
        editor.setSchema(p.connection().isEmpty() ? Schema.EMPTY : schemas.of(p.connection()));
        // with no open database, the text is prompts and notes: nothing is coloured as SQL
        editor.sqlLive(c.map(cs -> cs.status().isUsable()).orElse(false));
        running = s.runOf(p.id()).map(r -> r.status().isActive()).orElse(false)
                || x.map(SessionState::isBusy).orElse(false);
        stop.setEnabled(running);
        connectionNamed = c.isPresent();
        showTextTools();
        lock(x.map(SessionState::isCheckpointing).orElse(false));
        s.runOf(p.id()).filter(r -> r.status() == RunStatus.FAILED && r.requestId() != errorMarked).ifPresent(r -> {
            errorMarked = r.requestId();
            final int position = errorPosition(r.error());
            if (position > 0) {
                editor.markError(r.sql(), position);
            }
        });
        reloadWhenTrustChanged();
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
        run.setEnabled(!on);
        veil.show(on);
        showClear();
    }

    /** Whether the veil greys the panel; for tests. */
    @TestOnly
    public boolean veiled() {
        return veil.shown();
    }

    private static final Pattern POSITION = Pattern.compile("Position: (\\d+)");

    /** The 1-based position a database error names ("Position: 38"), or 0. */
    static int errorPosition(final String error) {
        final Matcher m = POSITION.matcher(error == null ? "" : error);
        if (!m.find()) {
            return 0;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (final NumberFormatException e) {
            return 0;
        }
    }

    /** Connects or disconnects the panel's connection; without one, opens the menu that binds one. */
    private void toggleConnection() {
        final Optional<ConnectionState> c = panel.connection().isEmpty() ? Optional.empty() : state.connection(panel.connection());
        if (c.isEmpty()) {
            connectionMenu().show(connectionToggle, 0, connectionToggle.getHeight());
            return;
        }
        intents.dispatch(c.get().status().isUsable() ? new Intent.CloseConnection(c.get().name()) : new Intent.OpenConnection(c.get().name()));
    }

    /** {@code text}, ending in "…" when it is longer than {@code most} characters. */
    static String cut(final String text, final int most) {
        return text.length() <= most ? text : text.substring(0, most - 1) + "…";
    }

    /** The database icon in the colour of {@code s}: blue open, amber on its way, red failed, grey closed. */
    static String connectionIcon(final Status s) {
        return switch (s) {
            case OPEN -> "database";
            case OPENING, CLOSING -> "database-starting";
            case FAILED -> "database-failed";
            case CLOSED -> "database-off";
        };
    }

    static String statusWord(final Status s) {
        return switch (s) {
            case OPEN -> "connected";
            case OPENING -> "connecting";
            case CLOSING -> "disconnecting";
            case FAILED -> "failed";
            case CLOSED -> "disconnected";
        };
    }

    public JPopupMenu connectionMenu() {
        final JPopupMenu m = new JPopupMenu();
        for (final ConnectionState c : state.connections()) {
            m.add(IconMenus.item(Plain.text(c.name() + "  " + c.spec().label()), "database",
                    () -> intents.dispatch(new Intent.BindConnection(panel.id(), c.name()))));
        }
        if (!panel.connection().isEmpty()) {
            m.addSeparator();
            m.add(IconMenus.item("Unbind", "unplug",
                    () -> intents.dispatch(new Intent.BindConnection(panel.id(), ""))));
        }
        if (state.connections().isEmpty()) {
            m.add(new JMenuItem("No connections; Help ▸ Manage connections… adds one",
                    Icons.get("info"))).setEnabled(false);
        }
        return m;
    }

    static Color color(final Status s) {
        return switch (s) {
            case OPEN -> Theme.OK;
            case OPENING, CLOSING -> Theme.ATTENTION;
            case FAILED -> Theme.DANGER;
            case CLOSED -> Theme.MUTED;
        };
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
}
