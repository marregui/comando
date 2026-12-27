package dev.marregui.comando.ui.widgets.transcript.render;

import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.ui.kit.icon.Icons;

/**
 * Hook notes that arrived one after another, as one closed line naming their events; open, each hook's text.
 * Hooks run on every prompt, so their output stays out of the way until asked for.
 */
final class HookGroupItem extends Item {

    private static final int TEXT_X = 18;
    private final List<NoteItem> hooks = new ArrayList<>();
    private final Fold fold = new Fold(false);
    private TextBox header;
    private int[] tops = new int[0];

    HookGroupItem(final NoteItem first) {
        super(first.block);
        hooks.add(first);
    }

    void add(final NoteItem hook) {
        hooks.add(hook);
        invalidate();
    }

    @TestOnly
    int size() {
        return hooks.size();
    }

    @TestOnly
    boolean isOpen() {
        return fold.isOpen();
    }

    @Override
    Fold fold() {
        return fold;
    }

    @Override
    List<Item> children() {
        return Collections.unmodifiableList(hooks);
    }

    /**
     * {@code hook · SessionStart}, or {@code hooks · UserPromptSubmit, SessionStart (3)}: the events in order of
     * arrival, and the count.
     */
    String title() {
        final Set<String> events = new LinkedHashSet<>();
        for (final NoteItem h : hooks) {
            events.add(h.hookEvent().isEmpty() ? "hook" : h.hookEvent());
        }
        final String names = String.join(", ", events);
        return hooks.size() == 1 ? "hook · " + names : "hooks · " + names + " (" + hooks.size() + ")";
    }

    @Override
    void dropLayout() {
        header = null;
    }

    @Override
    int doLayout(final int w, final Style s) {
        header = new TextBox(new Rich(s.small, s.outside).append(title() + (fold.isOpen() ? "  ▾" : "  ▸")))
                .noWrap();
        final int inner = Math.max(40, w - TEXT_X);
        int h = 2 + Math.max(14, header.layout(inner, s)) + 2;
        if (fold.isOpen()) {
            tops = new int[hooks.size()];
            for (int i = 0; i < hooks.size(); i++) {
                tops[i] = h;
                h += hooks.get(i).layout(inner, s);
            }
        }
        return h;
    }

    @Override
    void paint(final Graphics2D g, final int x, final int y, final Rectangle clip, final Marks marks) {
        Icons.get("settings", 12).paintIcon(marks.component(), g, x, y + 3);
        Paras.paintBox(g, header, x + TEXT_X, y + 2, clip, marks);
        if (!fold.isOpen()) {
            return;
        }
        for (int i = 0; i < hooks.size() && i < tops.length; i++) {
            final NoteItem hook = hooks.get(i);
            final int top = y + tops[i];
            if (top + hook.height >= clip.y && top <= clip.y + clip.height) {
                hook.paint(g, x + TEXT_X, top, clip, marks);
            }
        }
    }

    @Override
    void collect(final int x, final int y, final List<Placed> out) {
        if (!fold.isOpen()) {
            return;
        }
        for (int i = 0; i < hooks.size() && i < tops.length; i++) {
            hooks.get(i).collect(x + TEXT_X, y + tops[i], out);
        }
    }

    @Override
    void findTexts(final List<String> out) {
        if (fold.isOpen()) {
            for (final NoteItem hook : hooks) {
                hook.findTexts(out);
            }
        }
    }

    @Override
    Item toggleAt(final int px, final int py) {
        return py < 4 + header.height() ? this : null;
    }

    @Override
    boolean toggle() {
        fold.toggle();
        invalidate();
        return true;
    }

    @Override
    String text() {
        return title();
    }

    @Override
    String markdown() {
        final StringBuilder sb = new StringBuilder();
        for (final NoteItem h : hooks) {
            sb.append(sb.isEmpty() ? "" : "\n\n").append(h.markdown());
        }
        return sb.toString();
    }
}
