package dev.marregui.comando.ui.widgets.transcript.render;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.time.ZoneId;
import java.util.List;

import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.widgets.transcript.doc.MarkdownDoc;
import dev.marregui.comando.ui.widgets.transcript.doc.Para;

/** The item for each block kind. */
final class Items {

    /** A tool card's status while its call waits for the user; read through {@code KeyText}. */
    static final String WAITING = "waiting for your approval · ⌃2";
    /** The lines of a call's result a card shows. Chosen, not measured: a long read stays a card one can scroll by. */
    static final int MAX_RESULT_LINES = 400;
    /** The lines of a call's input, or of its diff, a card shows. Chosen, not measured, as the result's are. */
    static final int MAX_INPUT_LINES = 300;

    private Items() {
    }

    static Item of(final Block b) {
        return switch (b) {
            case Block.UserPrompt p -> new PromptItem(p);
            case Block.AssistantText t -> new TextItem(t);
            case Block.Thinking t -> new ThinkingItem(t);
            case Block.ToolCall c -> new ToolItem(c);
            case Block.Note n -> new NoteItem(n);
            case Block.TurnEnd t -> new TurnItem(t);
        };
    }

    static String clipLines(final String s, final int max) {
        int count = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n' && ++count == max) {
                int rest = 1;
                for (int j = i + 1; j < s.length(); j++) {
                    if (s.charAt(j) == '\n') {
                        rest++;
                    }
                }
                return s.substring(0, i) + "\n… " + rest + " more lines";
            }
        }
        return s;
    }

    /**
     * When something in the transcript happened, by this machine's clock and zone: "13:25" today, "Nov 12 13:25" on an
     * earlier day ({@link Labels#startedAt}); empty when it is not known ({@link Block#UNKNOWN_TIME}).
     */
    static String clock(final long atMillis) {
        return atMillis == Block.UNKNOWN_TIME ? ""
                : Labels.startedAt(atMillis, System.currentTimeMillis(), ZoneId.systemDefault());
    }

    /** The whole of {@link #clock}'s time, date, seconds and zone, for its tooltip; null when it is not known. */
    static String fullClock(final long atMillis) {
        return atMillis == Block.UNKNOWN_TIME ? null : Labels.fullAt(atMillis, ZoneId.systemDefault());
    }

    /** {@code body} in a fenced code block whose fence is longer than any backtick run inside it. */
    static String fence(final String language, final String body) {
        int longest = 0;
        int run = 0;
        for (int i = 0; i < body.length(); i++) {
            run = body.charAt(i) == '`' ? run + 1 : 0;
            longest = Math.max(longest, run);
        }
        final String f = "`".repeat(Math.max(3, longest + 1));
        return f + language + "\n" + body + (body.endsWith("\n") ? "" : "\n") + f;
    }

    static void fillRound(final Graphics2D g, final Color c, final int x, final int y, final int w, final int h) {
        g.setColor(c);
        g.fillRoundRect(x, y, w, h, Theme.RADIUS * 2, Theme.RADIUS * 2);
    }

    /**
     * Lays out {@code paras} one under another at {@code w}, the first at {@code y}, a list's items closer together
     * than paragraphs; each one's top goes to {@code tops}. Returns the bottom of the last.
     */
    static int stack(final List<Paras.View> paras, final int[] tops, final int y, final int w, final Style s) {
        int at = y;
        for (int i = 0; i < paras.size(); i++) {
            if (i > 0) {
                final boolean listRun = paras.get(i).para() instanceof Para.Text t
                        && t.kind() == Para.Kind.ITEM
                        && paras.get(i - 1).para() instanceof Para.Text p
                        && p.kind() == Para.Kind.ITEM;
                at += listRun ? s.paraGap / 3 : s.paraGap;
            }
            tops[i] = at;
            at += paras.get(i).layout(w, s);
        }
        return at;
    }

    /**
     * Paints the paragraphs {@link #stack} placed below {@code y} that cross the clip; the last ends at {@code
     * bottom}.
     */
    static void paintStack(
            final Graphics2D g,
            final List<Paras.View> paras,
            final int[] tops,
            final int x,
            final int y,
            final int bottom,
            final Rectangle clip,
            final Marks marks
    ) {
        for (int i = 0; i < paras.size(); i++) {
            final int top = y + tops[i];
            final int end = i + 1 < paras.size() ? y + tops[i + 1] : bottom;
            if (end < clip.y || top > clip.y + clip.height) {
                continue;
            }
            paras.get(i).paint(g, x, top, clip, marks);
        }
    }

    static void collectStack(
            final List<Paras.View> paras,
            final int[] tops,
            final int x,
            final int y,
            final Item owner,
            final List<Placed> out
    ) {
        for (int i = 0; i < paras.size(); i++) {
            paras.get(i).collect(x, y + tops[i], owner, out);
        }
    }

    /**
     * The text of each box {@link #collectStack} places: from {@code views} when laid out, else {@code markdown}
     * parsed and not kept.
     */
    static void findStack(final List<Paras.View> views, final String markdown, final List<String> out) {
        if (views != null) {
            for (final Paras.View v : views) {
                Paras.findTexts(v.para(), out);
            }
        } else {
            for (final Para p : MarkdownDoc.parse(markdown, false)) {
                Paras.findTexts(p, out);
            }
        }
    }
}
