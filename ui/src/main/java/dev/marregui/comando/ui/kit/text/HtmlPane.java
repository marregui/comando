package dev.marregui.comando.ui.kit.text;

import java.awt.Font;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.io.StringReader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.JEditorPane;
import javax.swing.JScrollPane;
import javax.swing.JViewport;
import javax.swing.UIManager;
import javax.swing.event.HyperlinkEvent;
import javax.swing.plaf.UIResource;
import javax.swing.text.AttributeSet;
import javax.swing.text.BadLocationException;
import javax.swing.text.Document;
import javax.swing.text.Element;
import javax.swing.text.ElementIterator;
import javax.swing.text.View;
import javax.swing.text.ViewFactory;
import javax.swing.text.html.HTML;
import javax.swing.text.html.HTMLDocument;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.StyleSheet;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.ui.kit.async.Debouncer;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.desktop.Links;
import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;

/**
 * A read-only HTML pane styled from the theme, for rendered Markdown. Every link is followed at a double click
 * (record 94): a link to a heading of the page ({@code #} and its id) scrolls to it; any other link, a web page or a
 * file, goes to the {@link LinkHandler}.
 */
public final class HtmlPane extends JEditorPane {

    /**
     * A page of more characters of Markdown than this is built beside the one shown, in slices: put at once it holds
     * the EDT for about 0.1 ms per 100 characters (measured on an M2 Max, 2026-12-28), so half the 200 ms budget at
     * twice this length.
     */
    static final int LONG_PAGE = 50_000;

    private static final System.Logger LOG = System.getLogger(HtmlPane.class.getName());

    /** A change of width smaller than this keeps the pictures as they are sized. */
    private static final int RESIZE_SLACK = 16;

    /** The pixel beside the text that Swing keeps for the caret, out of the width it lays the text out at. */
    private static final int CARET_WIDTH = 1;
    /** How long one slice of a long page's layout may take: under a frame of 60 Hz. */
    private static final long SLICE_NANOS = 10_000_000L;

    private static final Pattern HEADING = Pattern.compile("(<h[1-3][^>]*>)(.*?)(</h[1-3]>)", Pattern.DOTALL);

    /**
     * The sheet {@link #styles} last built and the rules it was built from; panes share it and never change it. Written
     * and read on the EDT, where panes are made and restyled; volatile for a test that asks for the sheet from its own
     * thread.
     */
    private static volatile Styles shared;

    /**
     * Sizes the pictures again once a resize settles: a page rendered before it was laid out had no width to fit. The
     * 150 ms settle is unmeasured, chosen as a pause longer than the steps of a window drag.
     */
    private final Debouncer resized = new Debouncer(150, () -> redraw(latest()));
    /** Keeps the view where the reader left it while the page changes. */
    private final ViewKeeper view = new ViewKeeper(this);

    /** Whether a fill is posted to the EDT: the arrivals of a burst are put in place by one fill. */
    private final AtomicBoolean fillPosted = new AtomicBoolean();
    /**
     * Runs, on a drawing or reading thread, when a diagram or picture the page waits for is ready. The one callback
     * the pane hands out, so the pane waits once for each, however often the page is rendered meanwhile.
     */
    private final Runnable arrived = () -> {
        if (fillPosted.compareAndSet(false, true)) {
            Edt.later(this::fill);
        }
    };
    /** What waits for the page being built to be shown, or given up. */
    private final List<Runnable> afterBuilding = new ArrayList<>();
    /**
     * The page of Markdown shown, kept so that a new width puts it in place again without rendering it; null when none
     * was shown or {@link #setHtml} replaced it. Package-visible for tests.
     */
    MarkdownPage page;
    /**
     * The diagrams and pictures of the page shown that were not ready when it was rendered: the id of the element
     * that stands in for each, and its HTML once it is ready, else null. Emptied at every render.
     */
    private Map<String, Supplier<String>> waitingFor = new LinkedHashMap<>();
    private LinkHandler links = href -> Links.open(href, this.page == null ? null : this.page.folder());
    /** The width the page's pictures and diagrams were sized for; -1 when it has none. */
    private int sizedFor = -1;

    /** Stops hearing the tint chosen; set while the pane is in a window. */
    private Runnable stopHearingTint;
    /** The ground the page's styles were made under. */
    private Ground styledGround = Theme.groundChosen();
    /** The tint the page's styles were made under. */
    private Tint styledTint = Theme.tint();
    /** The page being rendered in the theme chosen; null when none is. */
    private MarkdownPage recoloring;

    private int waitingIds;
    /** The long page being built to take the place of the one shown; null when none is. */
    private @Nullable Building building;
    /** True while a slice of a page not shown yet is laid out: its blocks ask, for nothing, that it be painted. */
    private boolean slicing;
    /** The look and feel changed while a long page is shown: the next page put takes the new one. */
    private boolean lookWaits;

    public HtmlPane() {
        setContentType("text/html");
        final OwnStyles kit = new OwnStyles();
        kit.setStyleSheet(styles());
        setEditorKit(kit);
        setEditable(false);
        setOpaque(false);
        putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, Boolean.TRUE);
        // the body's colour: the pane honours its display properties over the style sheet's
        setForeground(Theme.TRANSCRIPT_TEXT);
        // the page grows as its pictures arrive and settles as it is laid out at its width: a reader taken to a
        // heading and not scrolled since stays at the heading
        addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(final ComponentEvent e) {
                final String heading = view.heading();
                if (heading != null) {
                    scrollToHeading(heading);
                }
                if (building != null) {
                    building.sized();
                }
                if (sizedFor >= 0 && Math.abs(getWidth() - sizedFor) > RESIZE_SLACK) {
                    resized.request();
                }
            }
        });
        addHyperlinkListener(e -> {
            if (e.getEventType() != HyperlinkEvent.EventType.ACTIVATED) {
                return;
            }
            final String href = e.getURL() != null ? e.getURL().toString() : e.getDescription();
            if (href == null) {
                return;
            }
            // the pane activates a link at every click of a double click; a keyboard activation has no clicks. A link,
            // to a page or a file, is followed at the double click, as everywhere in comando (record 94)
            final int clicks = e.getInputEvent() instanceof MouseEvent m ? m.getClickCount() : 0;
            if (clicks != 0 && clicks != 2) {
                return;
            }
            final String raw = e.getDescription();
            if (raw != null && raw.startsWith("#")) {
                scrollToHeading(raw.substring(1));
            } else {
                links.open(href);
            }
        });
    }

    /**
     * Whether a move of a scroll bar made while {@code input} is dispatched puts its thumb where the reader points: a
     * drag of the thumb, or a press where the look and feel moves the thumb to the press (the middle button). A press
     * of the left button on the track steps a page. Only a move says so: a press that moves nothing is not one.
     */
    public static boolean placesTheThumb(final InputEvent input) {
        return ViewKeeper.placesTheThumbAlong(input) >= 0;
    }

    public void setLinkHandler(final LinkHandler handler) {
        links = handler;
    }

    /**
     * Scrolls the heading whose id is {@code fragment} (percent-decoded; the exact id first, then one differing only
     * in case) to the top of the view; the top of the page for an empty fragment. The caret goes there too, so a
     * render of a new version of the text keeps the reader there. False when the page has no such heading.
     */
    public boolean scrollToHeading(final String fragment) {
        final String wanted = decoded(fragment);
        int at = wanted.isEmpty() ? 0 : -1;
        int loose = -1;
        final ElementIterator it = new ElementIterator(getDocument());
        for (Element e = it.next(); e != null && at < 0; e = it.next()) {
            if (e.getAttributes().getAttribute(HTML.Attribute.ID) instanceof String id) {
                if (id.equals(wanted)) {
                    at = e.getStartOffset();
                } else if (loose < 0 && id.equalsIgnoreCase(wanted)) {
                    loose = e.getStartOffset();
                }
            }
        }
        if (at < 0) {
            at = loose;
        }
        if (at < 0) {
            return false;
        }
        return view.jump(fragment, at);
    }

    @Override
    public void addNotify() {
        super.addNotify();
        // a page's headings, table heads and rules are the tint chosen: another chosen, the page is drawn again
        stopHearingTint = Theme.onTint(this::followTheme);
        // a theme chosen while the pane was in no window went unheard
        followTheme();
    }

    @Override
    public void removeNotify() {
        if (stopHearingTint != null) {
            stopHearingTint.run();
            stopHearingTint = null;
        }
        super.removeNotify();
    }

    /**
     * Draws the page again when the ground or the tint chosen is not the one its styles were made under. A page of
     * Markdown is rendered off the EDT, and stays as it is until that is done: a long one takes longer than a frame.
     * Asked again while a render is under way, it starts no other: a theme chosen meanwhile is followed once it ends.
     */
    public void followTheme() {
        if (isStyledAsChosen()) {
            return;
        }
        final MarkdownPage shown = latest();
        if (shown == null) {
            final String html = getText();
            restyle();
            setText(html);
            return;
        }
        if (shown == recoloring) {
            return;
        }
        recoloring = shown;
        UiErrands.start("page-theme", () -> {
            MarkdownPage again = null;
            try {
                again = shown.inTheThemeChosen();
            } finally {
                final MarkdownPage rendered = again;
                Edt.later(() -> recolored(shown, rendered));
            }
        });
    }

    /** Shows {@code markdown} rendered here, its folder, marks and anchors those of the page shown before. */
    @TestOnly
    public void setMarkdown(final String markdown) {
        put(page == null
                ? MarkdownPage.render(markdown, null, MarkdownHtml.Marks.NONE, MarkdownHtml.Anchors.NONE)
                : MarkdownPage.render(markdown, page.folder(), page.marks(), page.anchors()));
    }

    /**
     * Shows {@code page}, rendered on any thread: what its marks name shaded as changed, its image links to a picture
     * on this machine as the picture, its Mermaid diagrams as pictures once {@link MermaidDiagrams} has drawn them.
     * Rendered again when another theme was chosen since. A long page shows once it is built, the one before it until
     * then; a caller with something to do at that moment uses {@link #prepare} and {@link #show}. EDT only.
     */
    public void showPage(final MarkdownPage page) {
        prepare(page, this::show);
    }

    /**
     * Makes {@code page} ready to {@link #show} and hands it to {@code ready}: before this returns for a short page;
     * for a page longer than {@link #LONG_PAGE} in a later event, once it is built and laid out beside the page shown,
     * which stays meanwhile. A pane with no width yet builds it once it has one. Only the newest page asked for is
     * handed over. EDT only.
     */
    public void prepare(final MarkdownPage page, final Consumer<ReadyPage> ready) {
        if (page.markdown().length() <= LONG_PAGE) {
            building = null;
            handOver(new ReadyPage(page, null), ready);
            return;
        }
        final Building mine = new Building(page, ready);
        building = mine;
        mine.start();
    }

    /**
     * Puts {@code ready}, which {@link #prepare} handed over, in place of the page shown, in the theme chosen by now. A
     * page being built meanwhile, the one shown before drawn again, is given up. EDT only.
     */
    public void show(final ReadyPage ready) {
        final boolean givenUp = building != null;
        building = null;
        view.forgetHeading();
        put(ready);
        if (givenUp) {
            built();
        }
    }

    /** Runs {@code then} once no page is being built: now, or after the one that is has been handed over. EDT only. */
    public void whenBuilt(final Runnable then) {
        if (building == null) {
            then.run();
        } else {
            afterBuilding.add(then);
        }
    }

    /**
     * Says that the pane's owner has just put the view at the reader's place, as after a new page: a change made to the
     * page before that, a picture put in or a redraw at a new width, may have found the view elsewhere, and now keeps
     * this place instead. EDT only.
     */
    public void viewPlaced() {
        view.placed();
    }

    /**
     * How far down the page the reader's place is: where the view is, or, while a change to the page has yet to put it
     * back, where it will be put. EDT only.
     */
    public int keptPlace() {
        return view.keptPlace();
    }

    /**
     * Whether the view is moving now only because the page changed: the caret's scroll that follows a change, and the
     * view put back where it was. A view that goes along with this one stays where it is then. False when the reader
     * moved the view since the change. EDT only.
     */
    public boolean movedByItsChange() {
        return view.movedByItsChange();
    }

    /**
     * Whether a change to the page has yet to put the view back where the reader left it: until then the view is
     * where the change took it. False once it is being taken to the reader's heading. EDT only.
     */
    public boolean awaitsPutBack() {
        return view.awaitsPutBack();
    }

    /** Whether the reader was taken to a heading and the view is still there. EDT only. */
    public boolean isAtHeading() {
        return view.heading() != null;
    }

    /** Lays the page shown out as {@code anchors} says, the view where the reader left it. */
    public void anchors(final MarkdownHtml.Anchors anchors) {
        final MarkdownPage last = latest();
        if (last != null && !anchors.equals(last.anchors())) {
            putAgain(MarkdownPage.render(last.markdown(), last.folder(), last.marks(), anchors));
        }
    }

    /**
     * The height on the page of each block that says its source line, by that line, the topmost when several say it,
     * and of the page's end under {@link MarkdownHtml.Anchors#END}. Empty while the pane has no size to lay it out at.
     */
    public NavigableMap<Integer, Integer> anchorHeights() {
        final NavigableMap<Integer, Integer> out = new TreeMap<>();
        if (getWidth() <= 0 || getHeight() <= 0) {
            return out;
        }
        final ElementIterator it = new ElementIterator(getDocument());
        try {
            for (Element e = it.next(); e != null; e = it.next()) {
                final AttributeSet a = e.getAttributes();
                // what is inside a block reads the block's attribute through it: only the block itself defines it
                if (a.isDefined(MarkdownHtml.LINE) && a.getAttribute(MarkdownHtml.LINE) instanceof String line) {
                    final Rectangle2D r = modelToView2D(e.getStartOffset());
                    if (r != null) {
                        out.putIfAbsent(Integer.valueOf(line), (int) r.getY());
                    }
                }
            }
        } catch (final BadLocationException e) {
            throw new IllegalStateException("an element's own offset", e);
        }
        out.put(MarkdownHtml.Anchors.END, getPreferredSize().height);
        return out;
    }

    /**
     * As the editor's, the move marked as the pane's own, which matters only while the reader holds a bar outside any
     * input: the caret's deferred scroll comes here. A move made here while the reader's input is dispatched, as Page
     * Down's, is the reader's all the same.
     */
    @Override
    public void scrollRectToVisible(final Rectangle r) {
        view.moving(() -> super.scrollRectToVisible(r));
    }

    /**
     * As the editor's, which makes and lays out every view of the page again in one event: for a long page the new look
     * waits until the page is built again under it, and comes with it.
     */
    @Override
    public void updateUI() {
        // null in the editor's own constructor, which sets the first look
        if (page == null || page.markdown().length() <= LONG_PAGE) {
            super.updateUI();
            if (building != null) {
                putAgain(building.page); // what is built of it is in the look before
            }
            return;
        }
        lookWaits = true;
        putAgain(latest());
    }

    /** As the editor's, but for what a page not shown yet asks as it is laid out. */
    @Override
    public void repaint(final long tm, final int x, final int y, final int width, final int height) {
        if (!slicing) {
            super.repaint(tm, x, y, width, height);
        }
    }

    /**
     * Shows {@code bodyHtml} as the page's body, in place of any page of Markdown; text from outside must be escaped
     * by the caller.
     */
    public void setHtml(final String bodyHtml) {
        building = null;
        built();
        takeLook();
        page = null;
        sizedFor = -1;
        waitingFor.clear();
        if (!isStyledAsChosen()) {
            restyle();
        }
        setBody(bodyHtml);
    }

    /** Runs now the redraw that waits for a resize to settle; false when none waits. For tests. */
    @TestOnly
    public boolean flushResize() {
        if (!resized.pending()) {
            return false;
        }
        resized.stop();
        redraw(latest());
        return true;
    }

    /** Puts in place now the pictures whose arrival is posted to the EDT; false when none is. For tests. */
    @TestOnly
    public boolean flushArrivals() {
        if (!fillPosted.get()) {
            return false;
        }
        fill();
        return true;
    }

    /**
     * The page's rules, over Swing's defaults. It reads as a turn's answer in the transcript: ivory text, headings in
     * the headings' serif and the chosen tint over a tinted rule, at the transcript's scale
     * ({@link Theme#headingScale()}), tinted table heads on a band of the tint's shade, bold brighter, code in the
     * content palette (record 101), quotes beside a tinted bar.
     */
    static StyleSheet styles() {
        final List<String> rules = rules();
        final Styles last = shared;
        if (last != null && last.rules().equals(rules)) {
            return last.sheet();
        }
        final StyleSheet css = new StyleSheet();
        css.addStyleSheet(new HTMLEditorKit().getStyleSheet());
        // Swing parses each length as a number first and catches the failure for "2px": building once per rule set
        // keeps that, and the parse, from repeating for every pane
        rules.forEach(css::addRule);
        shared = new Styles(rules, css);
        return css;
    }

    /** The HTML of the picture {@code file} holds, or of what stands in for it until it is read. */
    String picture(final Path file, final String alt) {
        final LocalImages.Picture p = LocalImages.current().picture(file, arrived);
        sizedFor = getWidth();
        final String html = pictureHtml(p, alt, file, pictureWidth());
        if (!(p instanceof LocalImages.Picture.Pending)) {
            return html;
        }
        final String id = waiting(() -> {
            final LocalImages.Picture now = LocalImages.current().picture(file, arrived);
            return now instanceof LocalImages.Picture.Pending ? null : pictureHtml(now, alt, file, pictureWidth());
        });
        // inline: the picture may sit in a line of text
        return "<span id=\"" + id + "\">" + html + "</span>";
    }

    /** {@code text} as an attribute's value: escaped, quotes included, so it cannot end the attribute. */
    static String attribute(final String text) {
        return MarkdownHtml.escape(text).replace("\"", "&quot;").replace("'", "&#39;");
    }

    /**
     * The HTML of a picture: the image, no wider than {@code maxWidth} points when that is positive; while it is read,
     * a muted note; when it cannot be shown, its alt text and why.
     */
    static String pictureHtml(final LocalImages.Picture p, final String alt, final Path file, final int maxWidth) {
        return switch (p) {
            case LocalImages.Picture.Ready r -> img(r.file(), r.width(), r.height(), maxWidth, alt);
            case LocalImages.Picture.Pending _ -> "<font color=\"" + Theme.hex(Theme.MUTED) + "\"><i>"
                    + MarkdownHtml.escape("loading " + file.getFileName() + "…") + "</i></font>";
            case LocalImages.Picture.Unavailable u -> "<i>" + MarkdownHtml.escape(alt.isEmpty() ? "image" : alt)
                    + "</i> <font color=\""
                    + Theme.hex(Theme.MUTED) + "\">(" + MarkdownHtml.escape(u.why()) + ")</font>";
        };
    }

    /** The HTML of a Mermaid block, or of what stands in for its picture until it is drawn. */
    String diagram(final String source) {
        final MermaidDiagrams.Diagram d = MermaidDiagrams.current().diagram(source, arrived);
        sizedFor = getWidth();
        final String html = diagramHtml(source, d, pictureWidth());
        if (!(d instanceof MermaidDiagrams.Diagram.Pending)) {
            return html;
        }
        final String id = waiting(() -> {
            final MermaidDiagrams.Diagram now = MermaidDiagrams.current().diagram(source, arrived);
            return now instanceof MermaidDiagrams.Diagram.Pending ? null : diagramHtml(source, now, pictureWidth());
        });
        return "<div id=\"" + id + "\">" + html + "</div>";
    }

    /**
     * The HTML of a Mermaid block: its picture, no wider than {@code maxWidth} points when that is positive; else its
     * source as code under a muted note saying why there is no picture yet.
     */
    static String diagramHtml(final String source, final MermaidDiagrams.Diagram d, final int maxWidth) {
        return switch (d) {
            case MermaidDiagrams.Diagram.Ready r -> "<p>"
                    + img(r.png(), r.width(), r.height(), maxWidth, "diagram") + "</p>";
            case MermaidDiagrams.Diagram.Pending _ -> note("drawing the diagram…") + code(source);
            case MermaidDiagrams.Diagram.Unavailable u -> note(u.why()) + code(source);
        };
    }

    /**
     * {@code html} with the characters of its first three levels of heading that {@code serif} cannot draw set in
     * Java's logical sans serif, as the transcript does: Swing's HTML draws a glyph its font lacks as nothing, and New
     * York lacks the arrow. Tags, entities and code inside a heading are left as they are.
     */
    static String fallBackInHeadings(final String html, final Font serif) {
        final Matcher m = HEADING.matcher(html);
        final StringBuilder out = new StringBuilder(html.length() + 64);
        while (m.find()) {
            final String inner = m.group(2);
            final StringBuilder h = new StringBuilder(inner.length() + 32);
            int code = 0;
            int i = 0;
            while (i < inner.length()) {
                final char c = inner.charAt(i);
                if (c == '<' || c == '&') {
                    int end = inner.indexOf(c == '<' ? '>' : ';', i);
                    end = end < 0 ? inner.length() - 1 : end;
                    final String piece = inner.substring(i, end + 1);
                    code += piece.startsWith("<code") ? 1 : piece.startsWith("</code") ? -1 : 0;
                    h.append(piece);
                    i = end + 1;
                    continue;
                }
                final int cp = inner.codePointAt(i);
                if (code > 0 || serif.canDisplay(cp)) {
                    h.appendCodePoint(cp);
                    i += Character.charCount(cp);
                    continue;
                }
                int j = i;
                while (j < inner.length() && inner.charAt(j) != '<' && inner.charAt(j) != '&'
                        && !serif.canDisplay(inner.codePointAt(j))) {
                    j += Character.charCount(inner.codePointAt(j));
                }
                h.append("<span style=\"font-family: Dialog\">").append(inner, i, j).append("</span>");
                i = j;
            }
            m.appendReplacement(out, Matcher.quoteReplacement(m.group(1) + h + m.group(3)));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String decoded(final String fragment) {
        try {
            return URLDecoder.decode(fragment.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (final IllegalArgumentException _) {
            return fragment;
        }
    }

    /** The page's rules under the theme, the tint and the font size as they are now. */
    private static List<String> rules() {
        final List<String> rules = new ArrayList<>();
        final String fg = Theme.hex(Theme.TRANSCRIPT_TEXT);
        final String border = Theme.hex(Theme.CARD_BORDER);
        final String muted = Theme.hex(Theme.MUTED);
        final String link = Theme.hex(Theme.LINK);
        final String mono = Theme.mono().getFamily();
        final String serif = Theme.serif().getFamily();
        final Tint tint = Theme.tint();
        final int size = UIManager.getFont("Label.font").getSize();
        final float[] scale = Theme.headingScale();
        rules.add("body { font-family: sans-serif; font-size: " + size + "pt; color: " + fg + "; margin: 0; }");
        rules.add("p { margin-top: 2px; margin-bottom: 6px; }");
        rules.add("h1, h2, h3 { font-family: '" + serif + "'; font-weight: bold; color: "
                + Theme.hex(tint.body) + "; }");
        rules.add("h1 { font-size: " + Math.round(size * scale[0]) + "pt; margin: 6px 0 4px 0; }");
        rules.add("h2 { font-size: " + Math.round(size * scale[1]) + "pt; margin: 6px 0 4px 0; }");
        rules.add("h3 { font-size: " + Math.round(size * scale[2]) + "pt; margin: 4px 0 2px 0; }");
        rules.add("h1, h2 { border-bottom-width: 1px; border-bottom-style: solid; border-bottom-color: "
                + Theme.hex(tint.headingRule())
                + "; padding-bottom: 3px; }");
        rules.add("b, strong { color: " + Theme.hex(Theme.ANSWER_STRONG) + "; }");
        rules.add("code { font-family: '" + mono + "'; color: " + Theme.hex(Theme.content().code)
                + "; background-color: "
                + Theme.hex(Theme.content().codeInlineGround) + "; }");
        rules.add("pre { font-family: '" + mono + "'; background-color: " + Theme.hex(Theme.content().codeGround)
                + "; padding: 6px; margin: 4px 0 6px 0; }");
        rules.add("pre.code code { color: " + fg + "; }");
        rules.add("a { color: " + link + "; }");
        rules.add("table { margin: 4px 0 6px 0; }");
        // the grid is the table's ground showing through one pixel between cells of the panel's ground: Swing draws a
        // CSS border as a polygon per side of every cell, and on the Metal pipeline each one flushes the render queue,
        // which froze the EDT for up to 4 s painting a page of tables; a cell's ground is one rectangle
        rules.add("table.grid { background-color: " + border + "; }");
        rules.add("th { padding: 2px 6px; color: " + Theme.hex(tint.highlight) + "; background-color: "
                + Theme.hex(tint.tableHeadGround()) + "; }");
        rules.add("td { padding: 2px 6px; background-color: " + Theme.hex(Theme.ground()) + "; }");
        rules.add("blockquote { margin-left: 8px; color: " + fg
                + "; font-style: italic; border-left-width: 3px; border-left-style: solid; "
                + "border-left-color: " + Theme.hex(tint.body) + "; padding-left: 8px; }");
        // front matter: its facts as a tab's card shows them, the key muted beside the value, no grid
        rules.add("table.front { margin: 0 0 8px 0; }");
        // Swing reads padding side by side, not a shorthand of four
        rules.add(
                "td.front-key { border-width: 0; padding-top: 1px; padding-bottom: 1px; padding-left: 0; "
                + "padding-right: 14px; color: "
                + muted + "; }");
        rules.add(
                "td.front-value { border-width: 0; padding-top: 1px; padding-bottom: 1px; padding-left: 0; "
                + "padding-right: 0; }");
        rules.add("ul, ol { margin-left: 18px; margin-top: 2px; margin-bottom: 4px; }");
        return rules;
    }

    /** {@code html} inside the link the element standing for it is in, if any: replacing the element drops its link. */
    private static String inItsLink(final Element stand, final String html) {
        if (stand.getAttributes().getAttribute(HTML.Tag.A) instanceof AttributeSet a
                && a.getAttribute(HTML.Attribute.HREF) instanceof String href) {
            return "<a href=\"" + attribute(href) + "\">" + html + "</a>";
        }
        return html;
    }

    /** An image of a file, no wider than {@code maxWidth} points when that is positive, its height scaled with it. */
    private static String img(final Path file, final int width, final int height, final int maxWidth,
                              final String alt) {
        int w = width;
        int h = height;
        if (maxWidth > 0 && w > maxWidth) {
            h = Math.max(1, (int) ((long) h * maxWidth / w));
            w = maxWidth;
        }
        return "<img src=\"" + attribute(file.toUri().toString()) + "\" width=\"" + w + "\" height=\"" + h + "\" alt=\""
                + attribute(alt) + "\">";
    }

    private static String note(final String text) {
        return "<p><font color=\"" + Theme.hex(Theme.MUTED) + "\"><i>" + MarkdownHtml.escape(text) + "</i></font></p>";
    }

    private static String code(final String source) {
        return "<pre class=\"code\"><code>" + MarkdownHtml.escape(source) + "</code></pre>";
    }

    private boolean isStyledAsChosen() {
        return styledGround == Theme.groundChosen() && styledTint == Theme.tint();
    }

    /** Puts {@code again}, {@code shown} rendered in the theme chosen, in its place; null when the render failed. */
    private void recolored(final MarkdownPage shown, final MarkdownPage again) {
        if (shown == recoloring) {
            recoloring = null;
        }
        // another page shown since is in its own colours
        if (shown != latest() || again == null) {
            return;
        }
        if (again.isInTheThemeChosen()) {
            putAgain(again);
        } else {
            followTheme();
        }
    }

    /** An empty document under the rules of the ground and the tint chosen, for the page put next. */
    private void restyle() {
        styledGround = Theme.groundChosen();
        styledTint = Theme.tint();
        final HTMLEditorKit kit = (HTMLEditorKit) getEditorKit();
        kit.setStyleSheet(styles());
        // setText fills the document it has, which keeps its first style sheet: a new document takes the new rules
        setDocument(kit.createDefaultDocument());
    }

    /** The page asked for last: the one being built, else the one shown. */
    private @Nullable MarkdownPage latest() {
        return building != null ? building.page : page;
    }

    /** Runs what waited for the page built, until something of it has another page built, which the rest waits for. */
    private void built() {
        if (building != null || afterBuilding.isEmpty()) {
            return;
        }
        try {
            afterBuilding.removeFirst().run();
        } finally {
            built(); // one that fails keeps none of the others waiting
        }
    }

    /** Gives {@code made} to the one who asked for it; what waited for it runs also when that fails. */
    private void handOver(final ReadyPage made, final Consumer<ReadyPage> ready) {
        try {
            ready.accept(made);
        } finally {
            built();
        }
    }

    /** Takes the look and feel that waits for a long page to go, if one does: the page goes first. */
    private void takeLook() {
        if (lookWaits) {
            lookWaits = false;
            setDocument(getEditorKit().createDefaultDocument());
            super.updateUI();
        }
    }

    private void put(final ReadyPage ready) {
        takeLook();
        final ReadyPage.Built built = ready.built;
        if (built == null) {
            put(ready.asItIs ? ready.page : ready.page.inTheThemeChosen());
            return;
        }
        view.hear();
        page = ready.page;
        sizedFor = built.sizedFor();
        waitingFor = built.waitingFor();
        styledGround = built.ground();
        styledTint = built.tint();
        final OwnStyles kit = (OwnStyles) getEditorKit();
        kit.setStyleSheet(built.styles());
        kit.laidOut = built.view();
        final Insets in = getInsets();
        final int width = built.width() + in.left + in.right + CARET_WIDTH;
        if (getWidth() != width) {
            // the bar the page brings narrows the pane once its height is known, which is asked at the pane's width
            // then: at another than the page was laid out at, the whole of it would be laid out again, twice
            setSize(width, getHeight());
        }
        try {
            setDocument(built.document());
        } finally {
            kit.laidOut = null;
        }
        if (!waitingFor.isEmpty()) {
            arrived.run(); // what arrived while the page was built had no page to be put in
        }
        followTheme(); // a theme chosen while it was built
    }

    private void put(final MarkdownPage page) {
        // the reader's moves and presses are heard from the first page shown, not from the first one drawn again
        view.hear();
        this.page = page;
        sizedFor = -1;
        waitingFor.clear();
        if (!isStyledAsChosen() && page.isInTheThemeChosen()) {
            restyle();
        }
        setBody(fallBackInHeadings(page.htmlFor(this), Theme.serif()));
    }

    private void setBody(final String bodyHtml) {
        setText("<html><body>" + bodyHtml + "</body></html>");
    }

    /** The widest a picture or diagram is shown, in points; zero or less when the pane has no width yet. */
    private int pictureWidth() {
        final Insets in = getInsets();
        return getWidth() - in.left - in.right - 8;
    }

    /** Records what stands in for a diagram or picture not ready yet; returns the id of the element standing in. */
    private String waiting(final Supplier<String> ready) {
        // a heading's id is GitHub's slug, which has no colon: the two cannot meet
        final String id = "comando:waiting:" + waitingIds++;
        waitingFor.put(id, ready);
        return id;
    }

    /**
     * Puts each diagram and picture that is ready in place of the element standing in for it, with the view where
     * the reader left it. The rest of the page is not rendered again: on a long page with many diagrams that takes
     * seconds, once for every diagram drawn.
     */
    private void fill() {
        fillPosted.set(false);
        final Map<String, String> ready = new LinkedHashMap<>();
        for (final Iterator<Map.Entry<String, Supplier<String>>> it = waitingFor.entrySet().iterator();
                it.hasNext(); ) {
            final Map.Entry<String, Supplier<String>> w = it.next();
            final String html = w.getValue().get();
            if (html != null) {
                ready.put(w.getKey(), html);
                it.remove();
            }
        }
        if (ready.isEmpty() || !(getDocument() instanceof HTMLDocument doc)) {
            return;
        }
        view.keeping(() -> {
            for (final Map.Entry<String, String> r : ready.entrySet()) {
                final Element stand = doc.getElement(r.getKey());
                if (stand == null) {
                    continue;
                }
                try {
                    doc.setOuterHTML(stand, inItsLink(stand, r.getValue()));
                } catch (final BadLocationException | IOException e) {
                    // not expected of Swing's own document; the whole page drawn again shows it all the same
                    LOG.log(System.Logger.Level.DEBUG, "cannot put a picture in place [id=" + r.getKey() + ']', e);
                    final MarkdownPage shown = page;
                    Edt.later(() -> redraw(shown));
                    return;
                }
            }
        });
    }

    /** {@code shown} again while it is the page shown, at a new width; {@link #followTheme} brings new colours. */
    private void redraw(final MarkdownPage shown) {
        if (shown != null && shown == latest()) {
            putAgain(shown);
        }
    }

    /** Puts {@code again}, another state of the page shown, in its place, the view where the reader left it. */
    private void putAgain(final MarkdownPage again) {
        if (building != null) {
            // another state of the page being built, which nobody has seen: it goes where that one was going
            prepare(again, building.ready);
            return;
        }
        prepare(again, ready -> view.keeping(() -> {
            final int caret = getCaretPosition();
            put(ready);
            // a step up or down that found no line has left the caret at -1
            setCaretPosition(Math.clamp(caret, 0, getDocument().getLength()));
        }));
    }

    /** The width the pane's page is laid out at once a page longer than the view is shown; 0 or less for none yet. */
    private int pageWidth() {
        final Insets in = getInsets();
        int width = getWidth() - in.left - in.right - CARET_WIDTH;
        if (getParent() instanceof JViewport vp && vp.getParent() instanceof JScrollPane sp
                && sp.getVerticalScrollBarPolicy() == JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED
                && !sp.getVerticalScrollBar().isVisible()) {
            width -= sp.getVerticalScrollBar().getPreferredSize().width;
        }
        return width;
    }

    /**
     * Receives the links double-clicked or activated from the keyboard, except those to a heading of the page: a web
     * page, a file beside the document, a {@code [[name]]} note. Unless set, {@link Links} follows them, read from the
     * page's folder.
     */
    public interface LinkHandler {
        void open(String href);
    }

    private record Styles(List<String> rules, StyleSheet sheet) {
    }

    /**
     * Swing's kit with a style sheet of its own: {@link HTMLEditorKit#setStyleSheet} sets one shared by every kit, so
     * one pane's rules would become every pane's.
     */
    private static final class OwnStyles extends HTMLEditorKit {
        private StyleSheet styles;
        /** The view of the document about to be set, laid out already; null when its views are to be made. */
        private @Nullable View laidOut;

        @Override
        public ViewFactory getViewFactory() {
            final View ready = laidOut;
            final ViewFactory made = super.getViewFactory();
            return ready == null ? made : e -> e == ready.getElement() ? ready : made.create(e);
        }

        @Override
        public StyleSheet getStyleSheet() {
            return styles;
        }

        @Override
        public void setStyleSheet(final StyleSheet s) {
            styles = s;
        }

        /** As Swing's, but read in memory of the page's own size. */
        @Override
        public Document createDefaultDocument() {
            final StyleSheet own = new StyleSheet();
            own.addStyleSheet(styles);
            final PageDocument empty = new PageDocument(own);
            empty.setParser(getParser());
            empty.setAsynchronousLoadPriority(4); // these two as Swing's kit sets them
            empty.setTokenThreshold(100);
            return empty;
        }
    }

    /**
     * A long page on its way to the pane: its document read off the EDT, then laid out in slices, an event each, so the
     * window's own events run between them. Given up when it is no longer the pane's {@link #building}. EDT only, but
     * for the reading.
     */
    private final class Building {
        private final MarkdownPage page;
        private final Consumer<ReadyPage> ready;
        private final Ground ground = Theme.groundChosen();
        private final Tint tint = Theme.tint();
        private final StyleSheet sheet = styles();
        private Map<String, Supplier<String>> waiting = Map.of();
        private int pictures = -1;
        /** The page's document once it is read. */
        private @Nullable HTMLDocument document;
        private @Nullable PageStage stage;
        /** Whether its document is read, or being read; not while it waits for the pane to have a width. */
        private boolean reading;
        /** The pane lost its width while the page was laid out, which goes on once it has one. */
        private boolean widthless;

        Building(final MarkdownPage page, final Consumer<ReadyPage> ready) {
            this.page = page;
            this.ready = ready;
        }

        void start() {
            if (!page.isInTheThemeChosen()) {
                UiErrands.start("page-theme", () -> {
                    MarkdownPage again = null;
                    try {
                        again = page.inTheThemeChosen();
                    } finally {
                        final MarkdownPage rendered = again;
                        Edt.later(() -> {
                            if (building != this) {
                                return;
                            }
                            if (rendered == null) {
                                handOver(ReadyPage.asItIs(page)); // the errand logs why
                            } else {
                                prepare(rendered, ready);
                            }
                        });
                    }
                });
                return;
            }
            if (pageWidth() > 0) {
                read();
            }
        }

        /** The pane has another size: a page that waited for a width is built, or built on. */
        void sized() {
            if (pageWidth() <= 0) {
                return;
            }
            if (!reading) {
                start();
            } else if (widthless) {
                widthless = false;
                slice();
            }
        }

        private void read() {
            reading = true;
            final String html = "<html><body>" + fallBackInHeadings(htmlHere(), Theme.serif()) + "</body></html>";
            final OwnStyles kit = new OwnStyles();
            kit.setStyleSheet(sheet);
            final HTMLDocument read = styledAsHere(kit);
            UiErrands.start("page-read", () -> {
                boolean whole = false;
                try {
                    kit.read(new StringReader(html), read, 0);
                    whole = true;
                } catch (final BadLocationException | IOException e) {
                    throw new IllegalStateException("cannot read a page's HTML [length=" + html.length() + ']', e);
                } finally {
                    final boolean usable = whole;
                    Edt.later(() -> {
                        if (building != this) {
                            return;
                        }
                        if (usable) {
                            document = read;
                            slice();
                        } else {
                            handOver(new ReadyPage(page, null)); // put as a short one is
                        }
                    });
                }
            });
        }

        /**
         * An empty document that has the pane's font and colour in its rules already. Swing adds them as a pane takes a
         * document and says that every style changed, in an event of its own, which lays the whole page out again; not
         * when the document has them.
         */
        private HTMLDocument styledAsHere(final OwnStyles kit) {
            final HTMLDocument empty = (HTMLDocument) kit.createDefaultDocument();
            final JEditorPane lender = new JEditorPane();
            lender.setEditorKit(kit);
            lender.putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, Boolean.TRUE);
            if (!(HtmlPane.this.getFont() instanceof UIResource)) {
                lender.setFont(HtmlPane.this.getFont()); // else the look's, which the pane may be yet to take
            }
            lender.setForeground(HtmlPane.this.getForeground());
            lender.setDocument(empty);
            lender.setDocument(kit.createDefaultDocument());
            return empty;
        }

        /** The page's HTML, what it waits for kept here: the pane's own is the shown page's until this one is put. */
        private String htmlHere() {
            final Map<String, Supplier<String>> shownWaits = waitingFor;
            final int shownFor = sizedFor;
            waitingFor = new LinkedHashMap<>();
            sizedFor = -1;
            try {
                return page.htmlFor(HtmlPane.this);
            } finally {
                waiting = waitingFor;
                pictures = sizedFor;
                waitingFor = shownWaits;
                sizedFor = shownFor;
            }
        }

        private void slice() {
            if (building != this || document == null) {
                return;
            }
            final int width = pageWidth();
            if (width <= 0) {
                widthless = true;
                return;
            }
            if (stage == null || stage.width() != width) {
                final OwnStyles kit = new OwnStyles();
                kit.setStyleSheet(sheet);
                stage = new PageStage(HtmlPane.this, document.getDefaultRootElement(), kit.getViewFactory(), width);
            } else if (laidOut(stage)) {
                final ReadyPage.Built built = new ReadyPage.Built(document, stage.page(), width, sheet, ground, tint,
                        waiting, pictures);
                // an event of its own: the page's last layout has just taken this one
                Edt.later(() -> {
                    if (building != this) {
                        return;
                    }
                    if (pageWidth() == width) {
                        handOver(new ReadyPage(page, built));
                    } else {
                        slice();
                    }
                });
                return;
            }
            Edt.later(this::slice);
        }

        /** Lays out a slice of {@code page}; whether that was the last. */
        private boolean laidOut(final PageStage page) {
            boolean stepped = false;
            slicing = true;
            try {
                final boolean last = page.step(SLICE_NANOS);
                stepped = true;
                return last;
            } finally {
                slicing = false;
                if (!stepped) {
                    handOver(new ReadyPage(this.page, null)); // put as a short one is, not waited for for ever
                }
            }
        }

        private void handOver(final ReadyPage made) {
            building = null;
            HtmlPane.this.handOver(made, ready);
        }
    }

}
