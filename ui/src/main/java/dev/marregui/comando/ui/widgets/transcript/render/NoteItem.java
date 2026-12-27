package dev.marregui.comando.ui.widgets.transcript.render;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.Shape;
import java.awt.font.TextLayout;
import java.util.List;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.ui.kit.format.Json;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.theme.Theme;

final class NoteItem extends Item {

    private static final int TEXT_X = 18;
    private static final int ARROW = 16;
    private static final String COPY_DIAGNOSTICS = "Copy diagnostics";

    /** A hook inside a group shows its whole text and has no fold of its own. */
    private final boolean member;
    private final Fold fold;

    private TextBox line;
    private TextBox full;
    private TextLayout arrowOpen;
    private TextLayout arrowClosed;
    private TextLayout copy;
    private boolean copyVisible;
    private int copyY;
    private float lineWidth;
    private boolean more;
    private boolean expandable;
    private Style built;

    NoteItem(final Block.Note b) {
        this(b, false);
    }

    NoteItem(final Block.Note b, final boolean member) {
        super(b);
        this.member = member;
        fold = new Fold(member || b.kind() == Block.NoteKind.ERROR);
    }

    /** A hook's output, shown inside a hook group. */
    boolean isHook() {
        return member;
    }

    /** The hook's name as the stream gave it ({@code SessionStart:startup}); empty for other notes. */
    String hookName() {
        final String t = note().text();
        final int sep = t.indexOf(": ");
        return note().kind() != Block.NoteKind.HOOK || sep < 0 ? "" : t.substring(0, sep);
    }

    /** The hook event: the hook's name without its matcher. */
    String hookEvent() {
        final String name = hookName();
        final int colon = name.indexOf(':');
        return colon < 0 ? name : name.substring(0, colon);
    }

    /** The text as shown, found and copied: a hook's JSON reply reads as the context it adds. */
    String shown() {
        final Block.Note n = note();
        if (n.kind() != Block.NoteKind.HOOK) {
            return n.text();
        }
        final String name = hookName();
        final String out = name.isEmpty() ? n.text() : n.text().substring(name.length() + 2);
        final String context = additionalContext(out);
        return context == null ? n.text() : name + ": " + context;
    }

    /**
     * The {@code hookSpecificOutput.additionalContext} of a hook's JSON reply when that is all the reply
     * says; null otherwise, so a reply with anything more is shown whole.
     */
    static String additionalContext(final String out) {
        final String t = out.strip();
        if (!t.startsWith("{")) {
            return null;
        }
        final JsonNode root = Json.parse(t);
        final JsonNode specific = root.path("hookSpecificOutput");
        if (root.size() != 1 || !specific.isObject() || !specific.path("additionalContext").isString()) {
            return null;
        }
        for (final var field : specific.properties()) {
            if (!field.getKey().equals("additionalContext") && !field.getKey().equals("hookEventName")) {
                return null;
            }
        }
        return specific.path("additionalContext").asString("");
    }

    @Override
    void changed(final Block previous, final Block next) {
        built = null;
    }

    @Override
    Fold fold() {
        return member ? null : fold;
    }

    @TestOnly
    boolean isOpen() {
        return fold.isOpen();
    }

    @Override
    void dropLayout() {
        built = null;
        line = null;
        full = null;
        copy = null;
        copyVisible = false;
    }

    @Override
    int doLayout(final int w, final Style s) {
        if (built != s) {
            built = s;
            final Block.Note n = note();
            final Color color = n.kind() == Block.NoteKind.ERROR ? Theme.DANGER : s.outside;
            final String t = shown();
            final int eol = t.indexOf('\n');
            more = eol >= 0;
            line = new TextBox(new Rich(s.small, color).append(more ? t.substring(0, eol) : t).linked(s.link))
                    .noWrap();
            full = new TextBox(new Rich(s.small, color)
                    .append(Items.clipLines(t, Items.MAX_RESULT_LINES)).linked(s.link));
            lineWidth = line.naturalWidth();
            arrowOpen = new TextLayout("▾", s.small, Style.FRC);
            arrowClosed = new TextLayout("▸", s.small, Style.FRC);
            copyVisible = n.diagnostics() != Block.FailureDiagnostics.NONE;
            copy = copyVisible ? new TextLayout(COPY_DIAGNOSTICS, s.small, Style.FRC) : null;
        }
        final int avail = textWidth(w);
        expandable = !member && (more || lineWidth > avail);
        int h = line.layout(avail, s);
        if (fold.isOpen()) {
            h = full.layout(avail, s);
        }
        copyY = 2 + Math.max(14, h) + 2;
        return copyVisible ? copyY + copyHeight() : copyY;
    }

    boolean copyDiagnosticsAt(final int px, final int py) {
        return copyVisible && px >= textX() && px < textX() + copy.getAdvance()
                && py >= copyY && py < copyY + copyHeight();
    }

    String diagnosticsText() {
        return note().diagnostics().text();
    }

    @Override
    void paint(final Graphics2D g, final int x, final int y, final Rectangle clip, final Marks marks) {
        final String icon = switch (note().kind()) {
            case ERROR -> "error";
            case DENIED, RETRY -> "warning";
            case INTERRUPT -> "interrupt";
            case COMMAND -> "palette";
            case HOOK -> "settings";
            default -> "info";
        };
        if (!member) {
            Icons.get(icon, 12).paintIcon(marks.component(), g, x, y + 3);
        }
        if (fold.isOpen()) {
            Paras.paintBox(g, full, x + textX(), y + 2, clip, marks);
        } else {
            final Shape old = g.getClip();
            g.clipRect(x + textX(), y, textWidth(width()), height);
            Paras.paintBox(g, line, x + textX(), y + 2, clip, marks);
            g.setClip(old);
        }
        if (expandable) {
            final TextLayout arrow = fold.isOpen() ? arrowOpen : arrowClosed;
            g.setColor(style().outside);
            arrow.draw(g, x + arrowX(), y + 2 + arrow.getAscent());
        }
        if (copyVisible) {
            g.setColor(style().link);
            copy.draw(g, x + textX(), y + copyY + copy.getAscent());
        }
    }

    @Override
    void collect(final int x, final int y, final List<Placed> out) {
        out.add(new Placed(fold.isOpen() ? full : line, x + textX(), y + 2, this));
    }

    @Override
    void findTexts(final List<String> out) {
        final String t = shown();
        final int eol = t.indexOf('\n');
        out.add(Rich.detab(fold.isOpen() ? Items.clipLines(t, Items.MAX_RESULT_LINES)
                : eol >= 0 ? t.substring(0, eol) : t));
    }

    /** Closed, the whole line opens it; open, the icon and the arrow close it and the text stays selectable. */
    @Override
    Item toggleAt(final int px, final int py) {
        if (!expandable || py >= 2 + line.height() + 2) {
            return null;
        }
        return !fold.isOpen() || px < textX() || px >= arrowX() ? this : null;
    }

    @Override
    boolean toggle() {
        if (!expandable) {
            return false;
        }
        fold.toggle();
        invalidate();
        return true;
    }

    @Override
    String text() {
        return shown();
    }

    @Override
    String markdown() {
        final String t = shown();
        return t.indexOf('\n') < 0 ? "_" + t + "_" : Items.fence("", t);
    }

    private Block.Note note() {
        return (Block.Note) block;
    }

    private int copyHeight() {
        return (int) Math.ceil(copy.getAscent() + copy.getDescent() + copy.getLeading()) + 4;
    }

    /** A hook inside a group sits under the group's icon and draws none of its own. */
    private int textX() {
        return member ? 0 : TEXT_X;
    }

    private int textWidth(final int w) {
        return Math.max(40, w - textX() - (member ? 0 : ARROW));
    }

    private int arrowX() {
        return textX() + Math.round(Math.min(lineWidth, textWidth(width()))) + 4;
    }
}
